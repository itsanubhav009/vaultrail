package dev.vaultrail;

import static org.assertj.core.api.Assertions.assertThat;

import dev.vaultrail.support.IntegrationTest;
import dev.vaultrail.support.Simultaneously;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The control experiment. Without locking, the same database loses updates. If this test failed,
 * the concurrency tests would prove nothing, because there would be no race for them to survive.
 */
class LostUpdateControlIT extends IntegrationTest {
    /** Fewer than the 20 connections in the pool: every writer must hold one while it waits. */
    private static final int WRITERS = 10;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private PlatformTransactionManager transactions;

    @BeforeEach
    void scratchTable() {
        sql.sql("DROP TABLE IF EXISTS scratch_balance").update();
        sql.sql("CREATE TABLE scratch_balance (balance bigint NOT NULL)").update();
        sql.sql("INSERT INTO scratch_balance VALUES (1000)").update();
    }

    @Test
    void naiveReadThenWriteLosesUpdates() {
        CyclicBarrier everyoneHasRead = new CyclicBarrier(WRITERS);

        withdrawOneEach("SELECT balance FROM scratch_balance", everyoneHasRead);

        // Ten withdrawals committed without an error, and nine of them left no trace.
        assertThat(scratchBalance()).isEqualTo(999);
    }

    @Test
    void lockingTheRowFirstLosesNone() {
        withdrawOneEach("SELECT balance FROM scratch_balance FOR UPDATE", null);

        assertThat(scratchBalance()).isEqualTo(1000 - WRITERS);
    }

    private void withdrawOneEach(String read, CyclicBarrier afterRead) {
        Simultaneously.run(WRITERS, i -> new TransactionTemplate(transactions).execute(status -> {
            long balance = jdbc.sql(read).query(Long.class).single();
            if (afterRead != null) {
                await(afterRead);
            }
            return jdbc.sql("UPDATE scratch_balance SET balance = ?")
                    .param(balance - 1)
                    .update();
        }));
    }

    private long scratchBalance() {
        return sql.sql("SELECT balance FROM scratch_balance").query(Long.class).single();
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await();
        } catch (InterruptedException | BrokenBarrierException e) {
            throw new IllegalStateException(e);
        }
    }
}
