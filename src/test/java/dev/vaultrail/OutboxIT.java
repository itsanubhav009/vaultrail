package dev.vaultrail;

import static dev.vaultrail.support.ApiClient.transfer;
import static org.assertj.core.api.Assertions.assertThat;

import dev.vaultrail.config.Housekeeping;
import dev.vaultrail.outbox.OutboxRelay;
import dev.vaultrail.support.ApiClient;
import dev.vaultrail.support.IntegrationTest;
import dev.vaultrail.support.Simultaneously;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class OutboxIT extends IntegrationTest {
    private static final String STREAM = "vaultrail.events";

    @Autowired
    private OutboxRelay relay;

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private Housekeeping housekeeping;

    @Autowired
    private PlatformTransactionManager transactions;

    private ApiClient sender;
    private UUID from;
    private UUID to;

    @BeforeEach
    void startWithAnEmptyOutbox() {
        sender = newUser();
        from = sender.openWallet("INR", 100_000);
        to = newUser().openWallet("INR");
        while (relay.publishBatch() > 0) {
            // Other tests leave their events behind.
        }
        redis.delete(STREAM);
    }

    @Test
    void aCommittedTransferIsPublishedAndARefusedOneIsNot() {
        String transactionId = sender.pay("/api/v1/transfers", transfer(from, to, 250))
                .json()
                .path("transactionId")
                .asText();
        sender.pay("/api/v1/transfers", transfer(from, to, 999_999));

        assertThat(relay.publishBatch()).isEqualTo(1);

        assertThat(published()).singleElement().satisfies(event -> {
            assertThat(event).containsEntry("type", "ledger.transfer").containsEntry("aggregateId", transactionId);
            assertThat(event.get("payload").toString()).contains("\"amountMinor\":250");
        });
    }

    @Test
    void parallelRelaysPublishEachEventOnce() {
        for (int i = 0; i < 30; i++) {
            sender.pay("/api/v1/transfers", transfer(from, to, 1));
        }

        List<Integer> counts = Simultaneously.run(4, i -> relay.publishBatch());
        int leftOver = relay.publishBatch();

        assertThat(counts.stream().mapToInt(Integer::intValue).sum() + leftOver).isEqualTo(30);
        assertThat(published().stream().map(e -> e.get("eventId")).distinct()).hasSize(30);
        assertThat(published()).hasSize(30);
    }

    @Test
    void aCrashBeforeTheCommitPublishesTheSameEventAgain() {
        sender.pay("/api/v1/transfers", transfer(from, to, 1));

        // The outer transaction rolls back after XADD, which is what a crash at that point does.
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            relay.publishBatch();
            status.setRollbackOnly();
        });
        relay.publishBatch();

        // At least once, not exactly once. The repeated eventId is what consumers go by.
        List<Map<Object, Object>> events = published();
        assertThat(events).hasSize(2);
        assertThat(events.get(0)).isEqualTo(events.get(1));
    }

    @Test
    void housekeepingDeletesOnlyOldPublishedEvents() {
        sender.pay("/api/v1/transfers", transfer(from, to, 1));
        relay.publishBatch();
        sql.sql("UPDATE outbox_events SET published_at = now() - interval '8 days'")
                .update();
        sender.pay("/api/v1/transfers", transfer(from, to, 1));

        housekeeping.run();

        assertThat(sql.sql("SELECT count(*) FROM outbox_events")
                        .query(Long.class)
                        .single())
                .isEqualTo(1);
    }

    private List<Map<Object, Object>> published() {
        return redis.opsForStream().range(STREAM, Range.unbounded()).stream()
                .map(record -> record.getValue())
                .toList();
    }
}
