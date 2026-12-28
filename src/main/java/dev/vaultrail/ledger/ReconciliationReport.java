package dev.vaultrail.ledger;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * @param imbalanceByCurrency sum of all entries per currency; every value must be 0
 * @param mismatchedWallets how many wallets disagree with the ledger or with their open holds
 * @param samples the first of them
 */
public record ReconciliationReport(
        Instant checkedAt,
        boolean clean,
        long wallets,
        long entries,
        Map<String, Long> imbalanceByCurrency,
        long mismatchedWallets,
        List<Mismatch> samples) {
    public record Mismatch(
            UUID walletId, long balanceMinor, long entriesSumMinor, long heldMinor, long openHoldsMinor) {}
}
