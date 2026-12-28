package dev.vaultrail;

import static dev.vaultrail.support.ApiClient.transfer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import dev.vaultrail.outbox.OutboxRelay;
import dev.vaultrail.support.ApiClient;
import dev.vaultrail.support.ApiClient.Response;
import dev.vaultrail.support.IntegrationTest;
import dev.vaultrail.support.Simultaneously;
import dev.vaultrail.support.TcpProxy;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Redis stops, or freezes, while the service is running. Money must not notice. */
@DirtiesContext
class RedisOutageIT extends IntegrationTest {
    private static final String TRANSFERS = "/api/v1/transfers";
    private static final TcpProxy PROXY =
            new TcpProxy(redisUri().getHost(), redisUri().getPort());

    @Autowired
    private OutboxRelay relay;

    @Autowired
    private StringRedisTemplate redis;

    private ApiClient sender;
    private UUID from;
    private UUID to;
    private final String key = UUID.randomUUID().toString();

    @DynamicPropertySource
    static void throughTheProxy(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.url", () -> "redis://localhost:" + PROXY.port());
    }

    @BeforeEach
    void wallets() {
        sender = newUser();
        // Its 1000 come from the top-up in awaitCacheInUse, which must count once however often it is sent.
        from = sender.openWallet("INR");
        to = newUser().openWallet("INR");
        awaitCacheInUse();
    }

    @AfterEach
    void bringRedisBack() {
        PROXY.restore();
        awaitRedis();
    }

    @Test
    void replaysAndConflictsStillWorkWhenRedisStops() {
        Response before = sender.pay(key, TRANSFERS, transfer(from, to, 100));

        stopRedis();
        Response replay = sender.pay(key, TRANSFERS, transfer(from, to, 100));
        Response conflict = sender.pay(key, TRANSFERS, transfer(from, to, 200));
        Response fresh = sender.pay(TRANSFERS, transfer(from, to, 100));

        assertThat(replay.isReplay()).isTrue();
        assertThat(replay.text()).isEqualTo(before.text());
        assertThat(conflict.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(fresh.status()).isEqualTo(201);
        assertThat(balance(from)).isEqualTo(800);
        assertReconciles();
    }

    @Test
    void simultaneousCopiesStillMoveMoneyOnceWhenRedisStops() {
        stopRedis();

        List<Response> responses = Simultaneously.run(50, i -> sender.pay(key, TRANSFERS, transfer(from, to, 100)));

        assertThat(responses).allSatisfy(r -> assertThat(r.status()).isEqualTo(201));
        assertThat(responses.stream().filter(r -> !r.isReplay())).hasSize(1);
        assertThat(balance(from)).isEqualTo(900);
        assertThat(entries(to)).isEqualTo(1);
    }

    @Test
    void aFrozenRedisCostsOneTimeoutAndNotOnePerRequest() {
        sender.pay(TRANSFERS, transfer(from, to, 10));
        double errorsBefore = metric("vaultrail.replay.cache.errors");
        PROXY.hang();

        long start = System.nanoTime();
        for (int i = 0; i < 10; i++) {
            assertThat(sender.pay(TRANSFERS, transfer(from, to, 10)).status()).isEqualTo(201);
        }
        Duration took = Duration.ofNanos(System.nanoTime() - start);

        // Two timeouts of 250 ms per request (one read, one write) would take five seconds.
        assertThat(took).isLessThan(Duration.ofSeconds(3));
        assertThat(metric("vaultrail.replay.cache.errors")).isGreaterThan(errorsBefore);
        assertThat(balance(from)).isEqualTo(1_000 - 110);
    }

    @Test
    void theServiceStaysReadyWithoutRedis() {
        stopRedis();

        assertThat(management().get("/actuator/health/readiness").status()).isEqualTo(200);
    }

    @Test
    void eventsWaitInTheOutboxUntilRedisIsBack() {
        publishEverything();
        stopRedis();
        assertThat(sender.pay(TRANSFERS, transfer(from, to, 100)).status()).isEqualTo(201);
        assertThat(unpublished()).isEqualTo(1);

        assertThatThrownBy(relay::publishBatch).isInstanceOf(DataAccessException.class);
        assertThat(unpublished()).isEqualTo(1);

        PROXY.restore();
        awaitRedis();
        publishEverything();
        assertThat(unpublished()).isZero();
    }

    /** Checks that Redis is really gone. Otherwise a wiring mistake here would make every test pass. */
    private void stopRedis() {
        PROXY.stop();
        assertThatThrownBy(() -> redis.hasKey("any")).isInstanceOf(DataAccessException.class);
    }

    private void publishEverything() {
        while (relay.publishBatch() > 0) {
            // Other tests may have left more than one batch behind.
        }
    }

    private long unpublished() {
        return sql.sql("SELECT count(*) FROM outbox_events WHERE published_at IS NULL")
                .query(Long.class)
                .single();
    }

    /** The previous test may have left the cache in its cooldown, where an outage goes unnoticed. */
    private void awaitCacheInUse() {
        String warmUp = UUID.randomUUID().toString();
        await().atMost(Duration.ofSeconds(10)).until(() -> {
            double before = metric("vaultrail.idempotent.requests", "outcome", "replayed_redis");
            sender.pay(warmUp, "/api/v1/wallets/" + from + "/top-ups", Map.of("amountMinor", 1_000));
            return metric("vaultrail.idempotent.requests", "outcome", "replayed_redis") > before;
        });
    }

    private void awaitRedis() {
        await().atMost(Duration.ofSeconds(30)).ignoreExceptions().until(() -> redis.hasKey("any") != null);
    }
}
