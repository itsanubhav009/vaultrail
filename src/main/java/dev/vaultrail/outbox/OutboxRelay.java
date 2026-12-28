package dev.vaultrail.outbox;

import dev.vaultrail.config.VaultrailProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Moves stored events to a Redis Stream, at least once. A crash after XADD and before COMMIT
 * publishes the batch again, so consumers must ignore an eventId they have already handled.
 *
 * <p>SKIP LOCKED lets several instances run this at the same time on different events. The price is
 * that the stream's order is only roughly the order of the events.
 */
@Component
public class OutboxRelay {
    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private record Event(long id, String type, String aggregateId, String payload) {}

    private final JdbcClient jdbc;
    private final StringRedisTemplate redis;
    private final TransactionTemplate tx;
    private final VaultrailProperties.Outbox config;
    private final Clock clock;
    private final Counter published;

    OutboxRelay(
            JdbcClient jdbc,
            StringRedisTemplate redis,
            PlatformTransactionManager manager,
            VaultrailProperties properties,
            Clock clock,
            MeterRegistry meters) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.tx = new TransactionTemplate(manager);
        this.config = properties.outbox();
        this.clock = clock;
        this.published = meters.counter("vaultrail.outbox.published");
    }

    @Scheduled(fixedDelayString = "${vaultrail.jobs.publish-outbox-every}")
    void publishPending() {
        try {
            while (publishBatch() == config.batchSize()) {
                // A full batch means there is probably more.
            }
        } catch (DataAccessException e) {
            log.warn("outbox not published, will try again: {}", e.toString());
        }
    }

    /** @return how many events were published */
    public int publishBatch() {
        Integer count = tx.execute(status -> {
            List<Event> events = jdbc.sql(
                            """
                            SELECT id, type, aggregate_id::text, payload FROM outbox_events
                             WHERE published_at IS NULL ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED""")
                    .param(config.batchSize())
                    .query(Event.class)
                    .list();
            if (events.isEmpty()) {
                return 0;
            }
            XAddOptions trim = XAddOptions.maxlen(config.maxStreamLength()).approximateTrimming(true);
            for (Event event : events) {
                redis.opsForStream()
                        .add(
                                StreamRecords.mapBacked(Map.of(
                                                "eventId", String.valueOf(event.id()),
                                                "type", event.type(),
                                                "aggregateId", event.aggregateId(),
                                                "payload", event.payload()))
                                        .withStreamKey(config.stream()),
                                trim);
            }
            jdbc.sql("UPDATE outbox_events SET published_at = :now WHERE id IN (:ids)")
                    .param("now", clock.instant().atOffset(ZoneOffset.UTC))
                    .param("ids", events.stream().map(Event::id).toList())
                    .update();
            return events.size();
        });
        published.increment(count);
        return count;
    }

    public int deletePublishedBefore(Instant cutoff) {
        return jdbc.sql("DELETE FROM outbox_events WHERE published_at < ?")
                .param(cutoff.atOffset(ZoneOffset.UTC))
                .update();
    }
}
