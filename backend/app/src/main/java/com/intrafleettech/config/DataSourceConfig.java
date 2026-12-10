package com.intrafleettech.config;

import com.intrafleettech.tenancy.TenantTransactionManager;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;

/**
 * Three connection pools, one per database role:
 * <ul>
 *   <li>tenant (ift_app, primary): every API query; row-level security applies; tenant set per transaction.</li>
 *   <li>system (ift_system, bypasses row-level security): ingest, background jobs, login and platform staff.
 *       Reach it only through {@link SystemDb} so every use is easy to find.</li>
 *   <li>traccar (ift_traccar_reader): read-only access to Traccar's database for the reconciliation tailer.</li>
 * </ul>
 */
@Configuration
@EnableTransactionManagement
public class DataSourceConfig {

    public static final String SYSTEM_TX = "systemTransactionManager";

    @Bean
    @Primary
    public DataSource tenantDataSource(IftProperties properties) {
        return pool("ift-tenant", properties.db().url(), "ift_app", properties.db().appPassword(), 10, false, null);
    }

    @Bean
    public DataSource systemDataSource(IftProperties properties) {
        // Ingest locks a tracker's row first; reassigning a tracker holds that lock while it moves the tracker's
        // history. Nothing should wait for a row for long: fail, free the connection, and let the caller try again.
        return pool("ift-system", properties.db().url(), "ift_system", properties.db().systemPassword(), 12, false,
                "SET lock_timeout = '3s'");
    }

    @Bean
    public DataSource traccarDataSource(IftProperties properties) {
        // Traccar 6.18 turns tc_positions into a TimescaleDB hypertable with chunk skipping on "id". With TimescaleDB
        // 2.32 that plans "WHERE id > :cursor" as always false for chunks not yet compressed, so the reconciliation
        // tailer would never see a row. Turn chunk skipping off for our own sessions only; a no-op without TimescaleDB.
        return pool("traccar-reader", properties.traccar().dbUrl(), "ift_traccar_reader",
                properties.traccar().dbPassword(), 2, true,
                "SET timescaledb.enable_chunk_skipping = off; SET statement_timeout = '120s'");
    }

    @Bean
    @Primary
    public PlatformTransactionManager transactionManager(@Qualifier("tenantDataSource") DataSource dataSource) {
        return new TenantTransactionManager(dataSource);
    }

    @Bean(SYSTEM_TX)
    public PlatformTransactionManager systemTransactionManager(@Qualifier("systemDataSource") DataSource dataSource) {
        return new JdbcTransactionManager(dataSource);
    }

    @Bean
    public TenantDb tenantDb(@Qualifier("tenantDataSource") DataSource dataSource) {
        return new TenantDb(JdbcClient.create(dataSource));
    }

    @Bean
    public SystemDb systemDb(@Qualifier("systemDataSource") DataSource dataSource,
                             @Qualifier(SYSTEM_TX) PlatformTransactionManager transactionManager) {
        return new SystemDb(JdbcClient.create(dataSource), new TransactionTemplate(transactionManager));
    }

    @Bean
    public TraccarDb traccarDb(@Qualifier("traccarDataSource") DataSource dataSource) {
        return new TraccarDb(JdbcClient.create(dataSource));
    }

    private static DataSource pool(String name, String url, String user, String password, int size, boolean readOnly,
                                   String initSql) {
        HikariConfig config = new HikariConfig();
        if (initSql != null) {
            config.setConnectionInitSql(initSql);
        }
        config.setPoolName(name);
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(size);
        config.setMinimumIdle(1);
        config.setReadOnly(readOnly);
        // A connection that has gone dead without closing (a firewall, a paused host) must not hold a thread for ever;
        // the reconciliation tailer in particular would silently stop.
        config.addDataSourceProperty("socketTimeout", "180");
        config.addDataSourceProperty("connectTimeout", "10");
        // Start even if a database is briefly unreachable; health checks report it.
        config.setInitializationFailTimeout(-1);
        return new HikariDataSource(config);
    }

    /** Tenant-scoped database access (role ift_app). Use inside {@code @Transactional} methods. */
    public record TenantDb(JdbcClient jdbc) {
    }

    /** System database access (role ift_system, bypasses row-level security). */
    public record SystemDb(JdbcClient jdbc, TransactionTemplate tx) {
    }

    /** Read-only access to Traccar's database. */
    public record TraccarDb(JdbcClient jdbc) {
    }
}
