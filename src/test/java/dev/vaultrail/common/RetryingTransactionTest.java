package dev.vaultrail.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.vaultrail.config.LockingMode;
import dev.vaultrail.config.VaultrailProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.persistence.OptimisticLockException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

class RetryingTransactionTest {
    private final CountingTransactionManager manager = new CountingTransactionManager();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final AtomicInteger calls = new AtomicInteger();

    @Test
    void aLostRaceIsRetriedInANewTransaction() {
        String result = retrying(5).run(() -> {
            // Spring's exception and JPA's own: which one arrives depends on who called flush().
            return switch (calls.incrementAndGet()) {
                case 1 -> throw new OptimisticLockingFailureException("lost");
                case 2 -> throw new OptimisticLockException("lost");
                default -> "won";
            };
        });

        assertThat(result).isEqualTo("won");
        assertThat(manager.begun).isEqualTo(3);
        assertThat(manager.rolledBack).isEqualTo(2);
        assertThat(manager.committed).isEqualTo(1);
        assertThat(meters.counter("vaultrail.tx.conflicts", "reason", "version", "retried", "true")
                        .count())
                .isEqualTo(2);
    }

    @Test
    void itGivesUpAfterTheConfiguredAttempts() {
        assertThatThrownBy(() -> failAlways(4, new OptimisticLockingFailureException("lost")))
                .isInstanceOf(ContentionException.class)
                .hasMessageContaining("4 attempt");
        assertThat(calls).hasValue(4);
    }

    @Test
    void aDeadlockIsRetriedAndALockTimeoutIsNot() {
        assertThatThrownBy(() -> failAlways(3, sql("40P01"))).isInstanceOf(ContentionException.class);
        assertThat(calls).hasValue(3);

        calls.set(0);
        assertThatThrownBy(() -> failAlways(3, sql("55P03"))).isInstanceOf(ContentionException.class);
        assertThat(calls).hasValue(1);
    }

    @Test
    void everythingElseGoesStraightToTheCaller() {
        RuntimeException uniqueViolation = sql("23505");

        assertThatThrownBy(() -> failAlways(3, uniqueViolation)).isSameAs(uniqueViolation);
        assertThat(calls).hasValue(1);
    }

    @Test
    void theBackoffStaysUnderItsDoublingCap() {
        Duration base = Duration.ofMillis(5);
        Duration max = Duration.ofMillis(200);
        for (int i = 0; i < 1_000; i++) {
            assertThat(RetryingTransaction.backoffMillis(1, base, max)).isBetween(0L, 5L);
            assertThat(RetryingTransaction.backoffMillis(4, base, max)).isBetween(0L, 40L);
            assertThat(RetryingTransaction.backoffMillis(1_000, base, max)).isBetween(0L, 200L);
        }
    }

    private void failAlways(int maxAttempts, RuntimeException failure) {
        retrying(maxAttempts).run(() -> {
            calls.incrementAndGet();
            throw failure;
        });
    }

    private RetryingTransaction retrying(int maxAttempts) {
        var retry = new VaultrailProperties.Retry(maxAttempts, Duration.ofMillis(1), Duration.ofMillis(2));
        return new RetryingTransaction(
                manager, new VaultrailProperties(LockingMode.OPTIMISTIC, retry, null, null, null, null, null), meters);
    }

    private static RuntimeException sql(String state) {
        return new DataIntegrityViolationException("wrapped", new RuntimeException(new SQLException("x", state)));
    }

    private static class CountingTransactionManager extends AbstractPlatformTransactionManager {
        int begun;
        int committed;
        int rolledBack;

        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            begun++;
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            committed++;
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
            rolledBack++;
        }
    }
}
