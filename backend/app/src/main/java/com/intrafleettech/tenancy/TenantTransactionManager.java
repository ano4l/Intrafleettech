package com.intrafleettech.tenancy;

import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

/**
 * Transaction manager for the tenant-scoped datasource (role ift_app). At the start of every transaction it sets
 * {@code app.tenant_id} for that transaction only ({@code set_config(..., true)}, the equivalent of SET LOCAL), so a
 * pooled connection can never carry one client's setting into another client's request. With no tenant in context
 * the setting is empty and every row-level security policy matches nothing.
 */
public class TenantTransactionManager extends JdbcTransactionManager {

    public TenantTransactionManager(DataSource dataSource) {
        super(dataSource);
    }

    @Override
    protected void prepareTransactionalConnection(Connection connection, TransactionDefinition definition)
            throws SQLException {
        super.prepareTransactionalConnection(connection, definition);
        String tenant = TenantContext.currentTenantId().map(String::valueOf).orElse("");
        try (PreparedStatement statement = connection.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
            statement.setString(1, tenant);
            statement.execute();
        }
    }
}
