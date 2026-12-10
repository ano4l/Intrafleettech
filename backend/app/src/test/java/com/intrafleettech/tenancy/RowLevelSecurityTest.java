package com.intrafleettech.tenancy;

import com.intrafleettech.support.IntegrationTest;
import com.intrafleettech.support.TestDatabase;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Database-level tenant isolation (progress.md P1-2): the API role sees only the tenant set for its transaction,
 * sees nothing when none is set, and cannot write another tenant's rows, whatever SQL it runs.
 */
class RowLevelSecurityTest extends IntegrationTest {

    private Connection connectAsApp() throws SQLException {
        return DriverManager.getConnection(TestDatabase.url("ift"), "ift_app", TestDatabase.APP_PASSWORD);
    }

    private static void setTenant(Connection c, Long tenantId) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT set_config('app.tenant_id', ?, false)")) {
            s.setString(1, tenantId == null ? "" : tenantId.toString());
            s.execute();
        }
    }

    private static long count(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private long newTenantRow() {
        return systemDb.jdbc().sql("INSERT INTO tenant (name) VALUES (:n) RETURNING id")
                .param("n", "rls " + unique()).query(Long.class).single();
    }

    private void newVehicle(long tenantId) {
        systemDb.jdbc().sql("INSERT INTO vehicle (tenant_id, reg_no) VALUES (:t, :r)")
                .param("t", tenantId).param("r", "RLS" + unique()).update();
    }

    @Test
    void appRoleSeesOnlyItsTenantAndNothingWithoutOne() throws Exception {
        long a = newTenantRow();
        long b = newTenantRow();
        newVehicle(a);
        newVehicle(a);
        newVehicle(b);
        try (Connection c = connectAsApp()) {
            setTenant(c, null);
            assertThat(count(c, "SELECT count(*) FROM vehicle")).isZero();
            assertThat(count(c, "SELECT count(*) FROM tenant")).isZero();

            setTenant(c, a);
            assertThat(count(c, "SELECT count(*) FROM vehicle")).isEqualTo(2);
            assertThat(count(c, "SELECT count(*) FROM vehicle WHERE tenant_id = " + b)).isZero();
            assertThat(count(c, "SELECT count(*) FROM tenant")).isEqualTo(1);

            setTenant(c, b);
            assertThat(count(c, "SELECT count(*) FROM vehicle")).isEqualTo(1);
        }
    }

    @Test
    void appRoleCannotWriteAnotherTenantsRows() throws Exception {
        long a = newTenantRow();
        long b = newTenantRow();
        newVehicle(b);
        try (Connection c = connectAsApp()) {
            setTenant(c, a);
            assertThatThrownBy(() -> c.createStatement().executeUpdate(
                    "INSERT INTO vehicle (tenant_id, reg_no) VALUES (" + b + ", 'SNEAKY" + unique() + "')"))
                    .hasMessageContaining("row-level security");
            // Updates of rows it cannot see touch nothing.
            assertThat(c.createStatement().executeUpdate("UPDATE vehicle SET name = 'x' WHERE tenant_id = " + b)).isZero();
            // Moving its own row to another tenant is refused.
            c.createStatement().executeUpdate("INSERT INTO vehicle (tenant_id, reg_no) VALUES (" + a + ", 'OWN" + unique() + "')");
            assertThatThrownBy(() -> c.createStatement().executeUpdate("UPDATE vehicle SET tenant_id = " + b))
                    .hasMessageContaining("row-level security");
        }
    }

    @Test
    void appRoleHasNoAccessToSystemOnlyTables() throws Exception {
        try (Connection c = connectAsApp()) {
            for (String table : List.of("refresh_token", "ingest_raw", "position_quarantine", "ingest_cursor")) {
                assertThatThrownBy(() -> count(c, "SELECT count(*) FROM " + table))
                        .as(table).hasMessageContaining("permission denied");
            }
            assertThatThrownBy(() -> c.createStatement().executeUpdate("UPDATE device SET status = 'RETIRED'"))
                    .hasMessageContaining("permission denied");
        }
    }

    /**
     * Rule 8 of progress.md, checked from the catalogue so a new table cannot be forgotten: every table the API
     * role can touch must have row-level security with a policy, and the API role must own nothing and not bypass it.
     */
    @Test
    void everyTableTheAppRoleCanReachIsProtected() throws Exception {
        List<String> unprotected = new ArrayList<>();
        try (Connection c = DriverManager.getConnection(TestDatabase.url("ift"), "ift_owner", TestDatabase.OWNER_PASSWORD);
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("""
                     SELECT c.relname, c.relrowsecurity,
                            (SELECT count(*) FROM pg_policy p WHERE p.polrelid = c.oid) AS policies,
                            has_table_privilege('ift_app', c.oid, 'SELECT,INSERT,UPDATE,DELETE') AS app_access,
                            pg_get_userbyid(c.relowner) AS owner, c.relkind,
                            CASE WHEN c.relkind = 'v' THEN pg_get_viewdef(c.oid) END AS viewdef
                     FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                     WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p', 'v', 'm')""")) {
            while (rs.next()) {
                String table = rs.getString("relname");
                if (rs.getString("owner").equals("ift_app")) {
                    unprotected.add(table + " (owned by ift_app)");
                }
                if (table.equals("flyway_schema_history")) {
                    continue;
                }
                if (!rs.getBoolean("app_access")) {
                    continue;
                }
                if ("v".equals(rs.getString("relkind"))) {
                    // Views run with their owner's rights, so they must filter on the transaction's tenant themselves.
                    if (!rs.getString("viewdef").contains("app_current_tenant()")) {
                        unprotected.add(table + " (view without tenant filter)");
                    }
                } else if (!rs.getBoolean("relrowsecurity") || rs.getLong("policies") == 0) {
                    unprotected.add(table);
                }
            }
            try (ResultSet chunks = s.executeQuery("""
                    SELECT count(*) FROM timescaledb_information.chunks ch
                    WHERE has_table_privilege('ift_app', format('%I.%I', ch.chunk_schema, ch.chunk_name)::regclass,
                                              'SELECT,INSERT,UPDATE,DELETE')""")) {
                chunks.next();
                assertThat(chunks.getLong(1)).as("TimescaleDB chunk tables reachable by ift_app").isZero();
            }
            try (ResultSet role = s.executeQuery("SELECT rolbypassrls, rolsuper FROM pg_roles WHERE rolname = 'ift_app'")) {
                role.next();
                assertThat(role.getBoolean(1)).as("ift_app bypasses RLS").isFalse();
                assertThat(role.getBoolean(2)).as("ift_app is superuser").isFalse();
            }
        }
        assertThat(unprotected).as("tables reachable by ift_app without row-level security").isEmpty();
    }

    /** TimescaleDB stores positions in chunk tables; reading a chunk directly must not leak other tenants. */
    @Test
    void positionChunksAreNotAWayAround() throws Exception {
        long a = newTenantRow();
        long b = newTenantRow();
        String imei = newImei();
        long device = systemDb.jdbc().sql("""
                        INSERT INTO device (imei, model, tenant_id, status) VALUES (:i, 'FMC150', :t, 'ACTIVE') RETURNING id""")
                .param("i", imei).param("t", a).query(Long.class).single();
        systemDb.jdbc().sql("""
                        INSERT INTO position (tenant_id, device_id, device_time, server_time, speed_kmh, fix_valid, source)
                        VALUES (:t, :d, :time, now(), 0, false, 'TEST')""")
                .param("t", a).param("d", device)
                .param("time", OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(1)).update();
        List<String> chunks = systemDb.jdbc().sql("""
                        SELECT format('%I.%I', chunk_schema, chunk_name) FROM timescaledb_information.chunks
                        WHERE hypertable_name = 'position'""")
                .query(String.class).list();
        assertThat(chunks).isNotEmpty();
        try (Connection c = connectAsApp()) {
            setTenant(c, b);
            assertThat(count(c, "SELECT count(*) FROM position_tenant WHERE device_id = " + device)).isZero();
            assertThatThrownBy(() -> count(c, "SELECT count(*) FROM position")).hasMessageContaining("permission denied");
            for (String chunk : chunks) {
                try {
                    assertThat(count(c, "SELECT count(*) FROM " + chunk + " WHERE device_id = " + device))
                            .as("rows of tenant A visible to tenant B through " + chunk).isZero();
                } catch (SQLException e) {
                    assertThat(e.getMessage()).contains("permission denied");
                }
            }
            setTenant(c, a);
            assertThat(count(c, "SELECT count(*) FROM position_tenant WHERE device_id = " + device)).isEqualTo(1);
            setTenant(c, null);
            assertThat(count(c, "SELECT count(*) FROM position_tenant")).isZero();
        }
    }
}
