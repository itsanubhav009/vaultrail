package dev.vaultrail;

import static dev.vaultrail.support.ApiClient.transfer;
import static org.assertj.core.api.Assertions.assertThat;

import dev.vaultrail.config.Housekeeping;
import dev.vaultrail.support.ApiClient;
import dev.vaultrail.support.ApiClient.Response;
import dev.vaultrail.support.IntegrationTest;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

class IdempotencyIT extends IntegrationTest {
    private static final String TRANSFERS = "/api/v1/transfers";

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private Housekeeping housekeeping;

    private ApiClient sender;
    private UUID from;
    private UUID to;
    private final String key = UUID.randomUUID().toString();

    @BeforeEach
    void wallets() {
        sender = newUser();
        from = sender.openWallet("INR", 1_000);
        to = newUser().openWallet("INR");
    }

    @Test
    void aRepeatIsAnsweredFromRedis() {
        Map<String, Object> body = Map.of(
                "fromWalletId", from, "toWalletId", to, "amountMinor", 100, "description", "Chai \u20b910 \u2615");
        Response first = sender.pay(key, TRANSFERS, body);
        double fromRedis = metric("vaultrail.idempotent.requests", "outcome", "replayed_redis");

        Response second = sender.pay(key, TRANSFERS, body);

        assertThat(first.status()).isEqualTo(201);
        assertThat(first.isReplay()).isFalse();
        assertThat(second.status()).isEqualTo(201);
        assertThat(second.isReplay()).isTrue();
        assertThat(second.text()).isEqualTo(first.text());
        assertThat(balance(from)).isEqualTo(900);
        assertThat(metric("vaultrail.idempotent.requests", "outcome", "replayed_redis"))
                .isEqualTo(fromRedis + 1);
    }

    @Test
    void aRepeatIsAnsweredFromPostgresWhenRedisHasForgottenIt() {
        Response first = sender.pay(key, TRANSFERS, transfer(from, to, 100));
        forgetInRedis();
        double fromPostgres = metric("vaultrail.idempotent.requests", "outcome", "replayed_postgres");

        Response second = sender.pay(key, TRANSFERS, transfer(from, to, 100));

        assertThat(second.isReplay()).isTrue();
        assertThat(second.text()).isEqualTo(first.text());
        assertThat(balance(from)).isEqualTo(900);
        assertThat(metric("vaultrail.idempotent.requests", "outcome", "replayed_postgres"))
                .isEqualTo(fromPostgres + 1);
    }

    @Test
    void theSameKeyWithAnotherBodyIsRefusedByRedisAndByPostgres() {
        sender.pay(key, TRANSFERS, transfer(from, to, 100));

        Response againstRedis = sender.pay(key, TRANSFERS, transfer(from, to, 200));
        forgetInRedis();
        Response againstPostgres = sender.pay(key, TRANSFERS, transfer(from, to, 200));

        assertThat(againstRedis.status()).isEqualTo(422);
        assertThat(againstRedis.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(againstPostgres.status()).isEqualTo(422);
        assertThat(againstPostgres.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(balance(from)).isEqualTo(900);
    }

    @Test
    void aKeyCannotBeReusedOnAnotherEndpoint() {
        sender.pay(key, "/api/v1/wallets/" + from + "/top-ups", Map.of("amountMinor", 100));

        Response response = sender.pay(key, TRANSFERS, transfer(from, to, 100));

        assertThat(response.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
    }

    @Test
    void twoUsersCanUseTheSameKey() {
        ApiClient other = newUser();
        UUID otherWallet = other.openWallet("INR", 500);
        sender.pay(key, TRANSFERS, transfer(from, to, 100));

        Response response = other.pay(key, TRANSFERS, transfer(otherWallet, to, 100));

        assertThat(response.status()).isEqualTo(201);
        assertThat(response.isReplay()).isFalse();
        assertThat(balance(to)).isEqualTo(200);
    }

    @Test
    void aRefusedRequestIsNotRemembered() {
        Response refused = sender.pay(key, TRANSFERS, transfer(from, to, 1_500));
        assertThat(refused.code()).isEqualTo("INSUFFICIENT_FUNDS");
        sender.pay("/api/v1/wallets/" + from + "/top-ups", Map.of("amountMinor", 1_000));

        Response retried = sender.pay(key, TRANSFERS, transfer(from, to, 1_500));

        assertThat(retried.status()).isEqualTo(201);
        assertThat(retried.isReplay()).isFalse();
        assertThat(balance(from)).isEqualTo(500);
    }

    @Test
    void everyMoneyEndpointInsistsOnAKey() {
        UUID any = UUID.randomUUID();
        Map<String, Object> amount = Map.of("amountMinor", 1);

        assertThat(sender.post(TRANSFERS, transfer(from, to, 1)).status()).isEqualTo(400);
        assertThat(sender.post("/api/v1/wallets/" + from + "/top-ups", amount).status())
                .isEqualTo(400);
        assertThat(sender.post("/api/v1/payments", ApiClient.payment(from, to, 1))
                        .status())
                .isEqualTo(400);
        assertThat(sender.post("/api/v1/payments/" + any + "/capture", amount).status())
                .isEqualTo(400);
        assertThat(sender.post("/api/v1/payments/" + any + "/void", "").status())
                .isEqualTo(400);
        assertThat(sender.post("/api/v1/payments/" + any + "/refunds", amount).status())
                .isEqualTo(400);
        assertThat(balance(from)).isEqualTo(1_000);
    }

    @Test
    void aKeyMustBePrintableAndShort() {
        assertThat(sender.pay("two words", TRANSFERS, transfer(from, to, 1)).code())
                .isEqualTo("INVALID_IDEMPOTENCY_KEY");
        assertThat(sender.pay("x".repeat(201), TRANSFERS, transfer(from, to, 1)).code())
                .isEqualTo("INVALID_IDEMPOTENCY_KEY");
    }

    @Test
    void housekeepingForgetsOldKeysOnly() {
        String recent = UUID.randomUUID().toString();
        sender.pay(key, TRANSFERS, transfer(from, to, 100));
        sender.pay(recent, TRANSFERS, transfer(from, to, 100));
        sql.sql("UPDATE idempotency_keys SET created_at = now() - interval '8 days' WHERE idem_key = ?")
                .param(key)
                .update();

        housekeeping.run();

        assertThat(sql.sql("SELECT idem_key FROM idempotency_keys WHERE idem_key IN (?, ?)")
                        .params(key, recent)
                        .query(String.class)
                        .list())
                .containsExactly(recent);
    }

    private void forgetInRedis() {
        assertThat(redis.delete(redis.keys("vaultrail:idem:*:" + key))).isEqualTo(1);
    }
}
