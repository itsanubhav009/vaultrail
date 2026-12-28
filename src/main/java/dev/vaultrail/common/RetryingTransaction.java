package dev.vaultrail.common;

import dev.vaultrail.config.VaultrailProperties;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.persistence.OptimisticLockException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs work in a transaction and starts it again from the beginning when it loses a race.
 *
 * <p>The loop is outside the transaction because a transaction that lost cannot be continued: its
 * reads are stale and Postgres has aborted it. Every attempt gets a new transaction and a new
 * persistence context, so it reads the winner's result.
 */
@Component
public class RetryingTransaction {
    private final TransactionTemplate tx;
    private final VaultrailProperties.Retry retry;
    private final MeterRegistry meters;

    RetryingTransaction(PlatformTransactionManager manager, VaultrailProperties properties, MeterRegistry meters) {
        this.tx = new TransactionTemplate(manager);
        // READ COMMITTED is chosen, not just inherited: a statement that waited for a lock then sees
        // what the previous holder committed. The idempotency replay depends on it.
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.retry = properties.retry();
        this.meters = meters;
    }

    public <T> T run(Supplier<T> work) {
        for (int attempt = 1; ; attempt++) {
            try {
                return tx.execute(status -> work.get());
            } catch (RuntimeException e) {
                Conflict conflict = Conflict.of(e).orElseThrow(() -> e);
                boolean giveUp = conflict == Conflict.LOCK_TIMEOUT || attempt >= retry.maxAttempts();
                meters.counter(
                                "vaultrail.tx.conflicts",
                                "reason",
                                conflict.name().toLowerCase(),
                                "retried",
                                String.valueOf(!giveUp))
                        .increment();
                if (giveUp) {
                    throw new ContentionException("Gave up after " + attempt + " attempt(s). Nothing was changed.", e);
                }
                sleep(backoffMillis(attempt, retry.baseDelay(), retry.maxDelay()), e);
            }
        }
    }

    /**
     * Exponential backoff with full jitter: a random wait between zero and a doubling cap. Without
     * the randomness, transactions that collided once would wake together and collide again.
     */
    static long backoffMillis(int attempt, Duration base, Duration max) {
        long cap = Math.min(max.toMillis(), base.toMillis() << Math.min(attempt - 1, 20));
        return ThreadLocalRandom.current().nextLong(cap + 1);
    }

    private static void sleep(long millis, RuntimeException cause) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ContentionException("Interrupted while waiting to retry. Nothing was changed.", cause);
        }
    }

    enum Conflict {
        VERSION,
        DEADLOCK,
        /** Not retried: this request has already waited for the whole lock_timeout. */
        LOCK_TIMEOUT;

        static Optional<Conflict> of(Throwable e) {
            // The second type is what a direct EntityManager.flush() throws: Spring translates JPA
            // exceptions only when they pass through a repository.
            if (e instanceof OptimisticLockingFailureException || e instanceof OptimisticLockException) {
                return Optional.of(VERSION);
            }
            // Spring and Hibernate wrap the same Postgres error in different classes depending on
            // which of them ran the statement, so look at the SQLSTATE underneath.
            for (Throwable t = e; t != null; t = t.getCause()) {
                if (t instanceof SQLException sql && sql.getSQLState() != null) {
                    return switch (sql.getSQLState()) {
                        case "40P01" -> Optional.of(DEADLOCK);
                        case "55P03" -> Optional.of(LOCK_TIMEOUT);
                        default -> Optional.empty();
                    };
                }
            }
            return Optional.empty();
        }
    }
}
