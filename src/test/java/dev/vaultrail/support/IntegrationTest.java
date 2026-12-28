package dev.vaultrail.support;

import static org.assertj.core.api.Assertions.assertThat;

import dev.vaultrail.ledger.Reconciliation;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The whole service on a random port. The ledger cannot be emptied (that is one of its rules), so
 * tests share a database and isolate themselves by creating new users and wallets.
 */
@AutoConfigureObservability(tracing = false)
@SpringBootTest(
        webEnvironment = WebEnvironment.RANDOM_PORT,
        properties = {
            "management.server.port=0",
            // Tests call the jobs themselves, at the moment they choose.
            "vaultrail.jobs.enabled=false",
            "LOCK_TIMEOUT=2s",
            // Indirect, so that RedisOutageIT can put a proxy in front with a dynamic property.
            "spring.data.redis.url=${test.redis.url}",
            "vaultrail.jwt.secret=" + IntegrationTest.JWT_SECRET,
            "vaultrail.admin.email=" + IntegrationTest.ADMIN_EMAIL,
            "vaultrail.admin.password=" + IntegrationTest.PASSWORD
        })
public abstract class IntegrationTest {
    protected static final String JWT_SECRET = "only-used-by-the-tests-0123456789abcdef";
    protected static final String ADMIN_EMAIL = "admin@example.test";
    protected static final String PASSWORD = "correct horse battery";

    @LocalServerPort
    private int port;

    @LocalManagementPort
    private int managementPort;

    @Autowired
    protected MeterRegistry meters;

    @Autowired
    protected Reconciliation reconciliation;

    /** A connection outside the service, for looking at the tables and for attacking them. */
    protected final JdbcClient sql = TestInfrastructure.jdbc();

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> TestInfrastructure.JDBC_URL);
        registry.add("spring.datasource.username", () -> TestInfrastructure.DB_USER);
        registry.add("spring.datasource.password", () -> TestInfrastructure.DB_PASSWORD);
        registry.add("test.redis.url", TestInfrastructure.REDIS::toString);
    }

    protected static URI redisUri() {
        return TestInfrastructure.REDIS;
    }

    protected ApiClient anonymous() {
        return new ApiClient("http://localhost:" + port, null);
    }

    protected ApiClient management() {
        return new ApiClient("http://localhost:" + managementPort, null);
    }

    protected ApiClient withToken(String token) {
        return new ApiClient("http://localhost:" + port, token);
    }

    protected ApiClient newUser() {
        String email = UUID.randomUUID() + "@example.test";
        Map<String, String> credentials = Map.of("email", email, "password", PASSWORD);
        assertThat(anonymous().post("/api/v1/auth/register", credentials).status())
                .isEqualTo(201);
        return login(email);
    }

    protected ApiClient login(String email) {
        ApiClient.Response login = anonymous().post("/api/v1/auth/login", Map.of("email", email, "password", PASSWORD));
        assertThat(login.status()).isEqualTo(200);
        return withToken(login.json().path("accessToken").asText());
    }

    protected long balance(UUID wallet) {
        return sql.sql("SELECT balance_minor FROM wallets WHERE id = ?")
                .param(wallet)
                .query(Long.class)
                .single();
    }

    protected long held(UUID wallet) {
        return sql.sql("SELECT held_minor FROM wallets WHERE id = ?")
                .param(wallet)
                .query(Long.class)
                .single();
    }

    protected long entries(UUID wallet) {
        return sql.sql("SELECT count(*) FROM ledger_entries WHERE wallet_id = ?")
                .param(wallet)
                .query(Long.class)
                .single();
    }

    protected void assertReconciles() {
        assertThat(reconciliation.run())
                .satisfies(report ->
                        assertThat(report.clean()).as(report.toString()).isTrue());
    }

    /** Sum of a counter over the tags that are not given. */
    protected double metric(String name, String... tags) {
        return meters.find(name).tags(tags).counters().stream()
                .mapToDouble(Counter::count)
                .sum();
    }
}
