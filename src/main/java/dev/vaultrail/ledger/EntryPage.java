package dev.vaultrail.ledger;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** @param nextBefore pass as {@code before} to read the next page; null on the last page */
public record EntryPage(List<Entry> items, Long nextBefore) {
    public record Entry(
            long id,
            UUID transactionId,
            TransactionType type,
            long amountMinor,
            long balanceAfterMinor,
            String description,
            Instant createdAt) {}
}
