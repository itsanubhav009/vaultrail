package dev.vaultrail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.vaultrail.support.ApiClient;
import dev.vaultrail.support.IntegrationTest;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Attacks the ledger with plain SQL, as a buggy service or a person with psql could. */
class LedgerGuardsIT extends IntegrationTest {
    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private PlatformTransactionManager transactions;

    private UUID wallet;
    private UUID other;
    private UUID userId;

    @BeforeEach
    void fundedWallets() {
        ApiClient user = newUser();
        wallet = user.openWallet("INR", 1_000);
        other = newUser().openWallet("INR", 1_000);
        userId = sql.sql("SELECT owner_id FROM wallets WHERE id = ?")
                .param(wallet)
                .query(UUID.class)
                .single();
    }

    @Test
    void aBalancedTransactionWithMatchingBalancesIsAccepted() {
        // Shows that the refusals below are caused by what they change, not by this way of writing.
        inTransaction(() -> {
            UUID tx = header("INR");
            entry(tx, wallet, "INR", -100, 900);
            entry(tx, other, "INR", 100, 1_100);
            move(wallet, -100);
            move(other, 100);
        });

        assertThat(balance(wallet)).isEqualTo(900);
        assertReconciles();
    }

    @Test
    void entriesThatDoNotSumToZeroAreRejected() {
        assertRejected("is unbalanced", () -> {
            UUID tx = header("INR");
            entry(tx, wallet, "INR", -100, 900);
            entry(tx, other, "INR", 150, 1_150);
            move(wallet, -100);
            move(other, 150);
        });
    }

    @Test
    void aTransactionWithoutEntriesIsRejected() {
        assertRejected("is unbalanced", () -> header("INR"));
    }

    @Test
    void aBalanceCannotChangeWithoutAnEntry() {
        assertRejected("does not match its ledger balance", () -> move(wallet, 5_000));
    }

    @Test
    void anEntryCannotBeWrittenWithoutMovingTheBalance() {
        assertRejected("does not match its ledger balance", () -> {
            UUID tx = header("INR");
            entry(tx, wallet, "INR", -100, 900);
            entry(tx, other, "INR", 100, 1_100);
        });
    }

    @Test
    void anEntryMustContinueFromThePreviousBalance() {
        assertRejected("does not continue from balance", () -> {
            UUID tx = header("INR");
            entry(tx, wallet, "INR", -100, 1_000);
            entry(tx, other, "INR", 100, 1_000);
        });
    }

    @Test
    void anEntryMustUseItsWalletsCurrency() {
        assertRejected("violates foreign key constraint", () -> {
            UUID tx = header("USD");
            entry(tx, wallet, "USD", -100, 900);
        });
    }

    @Test
    void historyCannotBeEdited() {
        String appendOnly = "is append-only";
        assertRejected(appendOnly, () -> run("UPDATE ledger_entries SET amount_minor = 1 WHERE wallet_id = ?", wallet));
        assertRejected(appendOnly, () -> run("DELETE FROM ledger_entries WHERE wallet_id = ?", wallet));
        assertRejected(
                appendOnly, () -> run("UPDATE ledger_transactions SET description = 'x' WHERE created_by = ?", userId));
        assertRejected(appendOnly, () -> run("DELETE FROM ledger_transactions WHERE created_by = ?", userId));
        assertRejected(appendOnly, () -> jdbc.sql("TRUNCATE ledger_entries").update());
        assertRejected(appendOnly, () -> jdbc.sql("TRUNCATE ledger_transactions CASCADE")
                .update());
    }

    @Test
    void aUserWalletCannotGoBelowItsHolds() {
        run("UPDATE wallets SET held_minor = 600 WHERE id = ?", wallet);
        try {
            assertRejected("wallets_available_not_negative", () -> move(wallet, -500));
        } finally {
            run("UPDATE wallets SET held_minor = 0 WHERE id = ?", wallet);
        }
        assertRejected(
                "wallets_held_not_negative", () -> run("UPDATE wallets SET held_minor = -1 WHERE id = ?", wallet));
    }

    @Test
    void reconciliationFindsAWalletThatWasChangedBehindTheTriggersBack() {
        // Only a superuser can switch triggers off, which is what a bad restore or repair would do.
        inTransaction(() -> {
            jdbc.sql("SET LOCAL session_replication_role = replica").update();
            move(wallet, 7);
        });
        try {
            var report = reconciliation.run();
            assertThat(report.clean()).isFalse();
            assertThat(report.mismatchedWallets()).isEqualTo(1);
            assertThat(report.samples()).singleElement().satisfies(m -> {
                assertThat(m.walletId()).isEqualTo(wallet);
                assertThat(m.balanceMinor()).isEqualTo(1_007);
                assertThat(m.entriesSumMinor()).isEqualTo(1_000);
            });
            assertThat(management().get("/actuator/prometheus").text())
                    .contains("vaultrail_reconciliation_mismatched_wallets 1.0");
        } finally {
            // This UPDATE makes the balance right again, so the triggers let it through.
            move(wallet, -7);
        }
        assertReconciles();
    }

    private void assertRejected(String reason, Runnable attack) {
        assertThatThrownBy(() -> inTransaction(attack)).rootCause().hasMessageContaining(reason);
        assertThat(balance(wallet)).isEqualTo(1_000);
        assertThat(balance(other)).isEqualTo(1_000);
    }

    private void inTransaction(Runnable work) {
        new TransactionTemplate(transactions).executeWithoutResult(status -> work.run());
    }

    private UUID header(String currency) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO ledger_transactions (id, type, currency, created_by) VALUES (?, 'TRANSFER', ?, ?)")
                .params(id, currency, userId)
                .update();
        return id;
    }

    private void entry(UUID tx, UUID walletId, String currency, long amount, long balanceAfter) {
        jdbc.sql(
                        """
                        INSERT INTO ledger_entries (transaction_id, wallet_id, currency, amount_minor, balance_after_minor)
                        VALUES (?, ?, ?, ?, ?)""")
                .params(tx, walletId, currency, amount, balanceAfter)
                .update();
    }

    private void move(UUID walletId, long amount) {
        jdbc.sql("UPDATE wallets SET balance_minor = balance_minor + ? WHERE id = ?")
                .params(amount, walletId)
                .update();
    }

    private void run(String statement, UUID id) {
        assertThat(jdbc.sql(statement).param(id).update()).isPositive();
    }
}
