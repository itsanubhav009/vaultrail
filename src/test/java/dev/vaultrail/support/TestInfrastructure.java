package dev.vaultrail.support;

import java.net.URI;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Real Postgres and Redis, started once per JVM. By default both run in containers. On a machine
 * without Docker, set VAULTRAIL_TEST_JDBC_URL and VAULTRAIL_TEST_REDIS_URL to use existing servers.
 *
 * <p>Never H2 or a fake Redis: row locks, ON CONFLICT waiting for another transaction, deferred
 * triggers and SKIP LOCKED are exactly what the tests are about.
 */
final class TestInfrastructure {
    static final String JDBC_URL;
    static final String DB_USER;
    static final String DB_PASSWORD;
    static final URI REDIS;

    static {
        String jdbcUrl = System.getenv("VAULTRAIL_TEST_JDBC_URL");
        if (jdbcUrl != null) {
            JDBC_URL = jdbcUrl;
            DB_USER = System.getenv().getOrDefault("VAULTRAIL_TEST_DB_USER", "vaultrail");
            DB_PASSWORD = System.getenv().getOrDefault("VAULTRAIL_TEST_DB_PASSWORD", "");
            startFromEmptySchema();
        } else {
            // Not in try-with-resources on purpose: Testcontainers removes it when the JVM exits.
            @SuppressWarnings("resource")
            PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");
            postgres.start();
            JDBC_URL = postgres.getJdbcUrl();
            DB_USER = postgres.getUsername();
            DB_PASSWORD = postgres.getPassword();
        }

        String redisUrl = System.getenv("VAULTRAIL_TEST_REDIS_URL");
        if (redisUrl != null) {
            REDIS = URI.create(redisUrl);
        } else {
            @SuppressWarnings("resource")
            GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
            redis.start();
            REDIS = URI.create("redis://" + redis.getHost() + ":" + redis.getMappedPort(6379));
        }
    }

    private TestInfrastructure() {}

    static JdbcClient jdbc() {
        return JdbcClient.create(new DriverManagerDataSource(JDBC_URL, DB_USER, DB_PASSWORD));
    }

    /** Wipes the database, so it insists on a name that says it is meant for this. */
    private static void startFromEmptySchema() {
        String database =
                jdbc().sql("SELECT current_database()").query(String.class).single();
        if (!database.endsWith("_test")) {
            throw new IllegalStateException("refusing to wipe " + database + ": the name must end in _test");
        }
        jdbc().sql("DROP SCHEMA public CASCADE").update();
        jdbc().sql("CREATE SCHEMA public").update();
    }
}
