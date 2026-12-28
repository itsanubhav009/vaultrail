package dev.vaultrail.ledger;

import dev.vaultrail.outbox.Outbox;
import dev.vaultrail.wallet.Wallet;
import jakarta.persistence.EntityManager;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** The only code that changes wallet balances. A balance and its ledger entry always move together. */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class Ledger {
    /** What a capture or refund belongs to. {@code originalTransactionId} is set only for refunds. */
    public record PaymentLink(UUID paymentId, UUID originalTransactionId) {}

    private final JdbcClient jdbc;
    private final EntityManager entityManager;
    private final Outbox outbox;

    Ledger(JdbcClient jdbc, EntityManager entityManager, Outbox outbox) {
        this.jdbc = jdbc;
        this.entityManager = entityManager;
        this.outbox = outbox;
    }

    public UUID post(TransactionType type, UUID userId, String description, Wallet from, Wallet to, long amount) {
        return post(type, userId, description, from, to, amount, new PaymentLink(null, null));
    }

    /** Moves {@code amount} between two wallets that were loaded through WalletLoader. */
    public UUID post(
            TransactionType type,
            UUID userId,
            String description,
            Wallet from,
            Wallet to,
            long amount,
            PaymentLink link) {
        if (amount <= 0) {
            throw new IllegalArgumentException("amount must be positive");
        }
        from.apply(-amount);
        to.apply(amount);
        // Send the wallet UPDATEs now. In optimistic mode this is where a lost race shows up, before
        // any more work is done. It also writes the payment row that the insert below refers to:
        // JDBC statements do not trigger Hibernate's automatic flush.
        entityManager.flush();

        UUID transactionId = UUID.randomUUID();
        jdbc.sql(
                        """
                        INSERT INTO ledger_transactions
                          (id, type, currency, payment_id, original_transaction_id, description, created_by)
                        VALUES (?, ?, ?, ?, ?, ?, ?)""")
                .params(
                        transactionId,
                        type.name(),
                        from.currency(),
                        link.paymentId(),
                        link.originalTransactionId(),
                        description,
                        userId)
                .update();
        jdbc.sql(
                        """
                        INSERT INTO ledger_entries
                          (transaction_id, wallet_id, currency, amount_minor, balance_after_minor)
                        VALUES (?, ?, ?, ?, ?), (?, ?, ?, ?, ?)""")
                .params(transactionId, from.id(), from.currency(), -amount, from.balance())
                .params(transactionId, to.id(), to.currency(), amount, to.balance())
                .update();
        outbox.append(
                "ledger." + type.name().toLowerCase(),
                transactionId,
                Map.of(
                        "transactionId", transactionId,
                        "fromWalletId", from.id(),
                        "toWalletId", to.id(),
                        "currency", from.currency(),
                        "amountMinor", amount));
        return transactionId;
    }

    public UUID captureOf(UUID paymentId) {
        return jdbc.sql("SELECT id FROM ledger_transactions WHERE payment_id = ? AND type = 'CAPTURE'")
                .param(paymentId)
                .query(UUID.class)
                .single();
    }

    /**
     * Keyset pagination: "the rows before id X" is an index range scan at any depth, and new entries
     * arriving at the top cannot shift a page. Within one wallet ids increase in commit order,
     * because writers of the same wallet are serialized, so no entry can appear behind the cursor.
     */
    @Transactional(readOnly = true)
    public EntryPage entries(UUID walletId, Long before, int limit) {
        List<EntryPage.Entry> rows = jdbc.sql(
                        """
                        SELECT e.id, e.transaction_id, t.type, t.description,
                               e.amount_minor, e.balance_after_minor, e.created_at
                          FROM ledger_entries e JOIN ledger_transactions t ON t.id = e.transaction_id
                         WHERE e.wallet_id = ? AND e.id < ?
                         ORDER BY e.id DESC LIMIT ?""")
                // One extra row tells whether there is another page without counting anything.
                .params(walletId, before == null ? Long.MAX_VALUE : before, limit + 1)
                .query((rs, n) -> new EntryPage.Entry(
                        rs.getLong("id"),
                        rs.getObject("transaction_id", UUID.class),
                        TransactionType.valueOf(rs.getString("type")),
                        rs.getLong("amount_minor"),
                        rs.getLong("balance_after_minor"),
                        rs.getString("description"),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()))
                .list();
        if (rows.size() <= limit) {
            return new EntryPage(rows, null);
        }
        List<EntryPage.Entry> page = List.copyOf(rows.subList(0, limit));
        return new EntryPage(page, page.getLast().id());
    }
}
