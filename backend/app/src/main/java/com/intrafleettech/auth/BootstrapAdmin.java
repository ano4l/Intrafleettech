package com.intrafleettech.auth;

import com.intrafleettech.config.DataSourceConfig.SystemDb;
import com.intrafleettech.config.IftProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/** Creates the first platform administrator from IFT_ADMIN_EMAIL / IFT_ADMIN_PASSWORD when none exists. */
@Component
public class BootstrapAdmin implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(BootstrapAdmin.class);

    private final SystemDb db;
    private final PasswordEncoder passwords;
    private final IftProperties.Bootstrap settings;

    public BootstrapAdmin(SystemDb db, PasswordEncoder passwords, IftProperties properties) {
        this.db = db;
        this.passwords = passwords;
        this.settings = properties.bootstrap();
    }

    @Override
    public void run(ApplicationArguments args) {
        if (settings.adminEmail() == null || settings.adminEmail().isBlank()) {
            return;
        }
        boolean exists = db.jdbc().sql("SELECT EXISTS (SELECT 1 FROM app_user WHERE role = 'PLATFORM_ADMIN')")
                .query(Boolean.class).single();
        if (exists) {
            return;
        }
        if (settings.adminPassword() == null || settings.adminPassword().length() < 12) {
            throw new IllegalStateException("IFT_ADMIN_PASSWORD must be at least 12 characters");
        }
        if (IftProperties.isPlaceholder(settings.adminPassword())) {
            throw new IllegalStateException("IFT_ADMIN_PASSWORD still has its placeholder value from .env.example");
        }
        db.jdbc().sql("""
                        INSERT INTO app_user (tenant_id, email, display_name, password_hash, role)
                        VALUES (NULL, :email, 'Platform administrator', :hash, 'PLATFORM_ADMIN')""")
                .param("email", settings.adminEmail().trim())
                .param("hash", passwords.encode(settings.adminPassword()))
                .update();
        log.info("Created the first platform administrator ({})", settings.adminEmail());
    }
}
