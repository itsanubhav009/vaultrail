package dev.vaultrail.config;

import dev.vaultrail.idempotency.IdempotencyStore;
import dev.vaultrail.outbox.OutboxRelay;
import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Deletes rows that have served their purpose. It never touches the ledger. */
@Component
public class Housekeeping {
    private static final Logger log = LoggerFactory.getLogger(Housekeeping.class);

    private final IdempotencyStore idempotencyKeys;
    private final OutboxRelay outbox;
    private final VaultrailProperties properties;
    private final Clock clock;

    Housekeeping(IdempotencyStore idempotencyKeys, OutboxRelay outbox, VaultrailProperties properties, Clock clock) {
        this.idempotencyKeys = idempotencyKeys;
        this.outbox = outbox;
        this.properties = properties;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${vaultrail.jobs.housekeeping-every}")
    public void run() {
        int keys = idempotencyKeys.deleteOlderThan(
                clock.instant().minus(properties.idempotency().retention()));
        int events = outbox.deletePublishedBefore(
                clock.instant().minus(properties.outbox().retention()));
        log.info("housekeeping deleted {} idempotency keys and {} published events", keys, events);
    }
}
