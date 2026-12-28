package dev.vaultrail.payment;

import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Limit;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Gives held money back once an authorization is past its deadline. Safe to run on every instance:
 * each payment is expired in its own transaction behind FOR UPDATE SKIP LOCKED, so two instances
 * never wait for each other, and one payment that fails does not stop the others.
 */
@Component
public class HoldExpiryJob {
    private static final Logger log = LoggerFactory.getLogger(HoldExpiryJob.class);
    private static final Limit BATCH = Limit.of(500);

    private final PaymentRepository payments;
    private final PaymentService service;
    private final Clock clock;

    HoldExpiryJob(PaymentRepository payments, PaymentService service, Clock clock) {
        this.payments = payments;
        this.service = service;
        this.clock = clock;
    }

    /** @return how many holds this run released */
    @Scheduled(fixedDelayString = "${vaultrail.jobs.expire-holds-every}")
    public int run() {
        List<UUID> candidates = payments.findExpiredHolds(clock.instant(), BATCH);
        int expired = 0;
        for (UUID id : candidates) {
            try {
                if (service.expire(id)) {
                    expired++;
                }
            } catch (RuntimeException e) {
                log.error("could not expire payment {}", id, e);
            }
        }
        return expired;
    }
}
