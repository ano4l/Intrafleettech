package com.intrafleettech.support;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * One TimescaleDB container for the whole test run, initialised by the same script as the dev stack
 * (deploy/postgres/initdb/010-ift.sh), so tests run against the real roles and row-level security.
 */
public final class TestDatabase {

    public static final String OWNER_PASSWORD = "test-owner-pw";
    public static final String APP_PASSWORD = "test-app-pw";
    public static final String SYSTEM_PASSWORD = "test-system-pw";
    public static final String TRACCAR_PASSWORD = "test-traccar-pw";
    public static final String READER_PASSWORD = "test-reader-pw";

    public static final String JWT_SECRET = "test-jwt-secret-0123456789-0123456789-abcdef";
    public static final String INGEST_SECRET = "test-ingest-secret-0123456789-0123456789-xyz";
    public static final String ADMIN_EMAIL = "platform@test.invalid";
    public static final String ADMIN_PASSWORD = "platform-admin-password-1";

    public static final Network NETWORK = Network.newNetwork();

    @SuppressWarnings("resource")
    public static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse(System.getProperty("ift.image.postgres", "timescale/timescaledb:2.32.2-pg17"))
                    .asCompatibleSubstituteFor("postgres"))
            .withNetwork(NETWORK)
            .withNetworkAliases("postgres")
            .withEnv("TIMESCALEDB_TELEMETRY", "off")
            .withEnv("IFT_OWNER_PASSWORD", OWNER_PASSWORD)
            .withEnv("IFT_APP_PASSWORD", APP_PASSWORD)
            .withEnv("IFT_SYSTEM_PASSWORD", SYSTEM_PASSWORD)
            .withEnv("TRACCAR_DB_PASSWORD", TRACCAR_PASSWORD)
            .withEnv("IFT_TRACCAR_READER_PASSWORD", READER_PASSWORD)
            .withCopyFileToContainer(MountableFile.forHostPath(deployFile("postgres/initdb/010-ift.sh"), 0755),
                    "/docker-entrypoint-initdb.d/010-ift.sh");

    private TestDatabase() {
    }

    public static synchronized void start() {
        if (!POSTGRES.isRunning()) {
            POSTGRES.start();
        }
    }

    public static String url(String database) {
        return "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432) + "/" + database;
    }

    public static void register(DynamicPropertyRegistry registry) {
        start();
        registry.add("ift.db.url", () -> url("ift"));
        registry.add("ift.db.app-password", () -> APP_PASSWORD);
        registry.add("ift.db.system-password", () -> SYSTEM_PASSWORD);
        registry.add("spring.flyway.url", () -> url("ift"));
        registry.add("spring.flyway.password", () -> OWNER_PASSWORD);
        registry.add("ift.traccar.db-url", () -> url("traccar"));
        registry.add("ift.traccar.db-password", () -> READER_PASSWORD);
        registry.add("ift.auth.jwt-secret", () -> JWT_SECRET);
        registry.add("ift.ingest.shared-secret", () -> INGEST_SECRET);
        registry.add("ift.bootstrap.admin-email", () -> ADMIN_EMAIL);
        registry.add("ift.bootstrap.admin-password", () -> ADMIN_PASSWORD);
    }

    /** Files under the repository's deploy folder; tests run from backend/app. */
    public static Path deployFile(String relative) {
        for (Path base = Path.of("").toAbsolutePath(); base != null; base = base.getParent()) {
            Path candidate = base.resolve("deploy").resolve(relative);
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("deploy/" + relative + " not found above " + Path.of("").toAbsolutePath());
    }
}
