package dev.vaultrail.wallet;

import java.time.Instant;
import java.util.UUID;

public record WalletView(
        UUID id, String currency, long balanceMinor, long heldMinor, long availableMinor, Instant createdAt) {
    public static WalletView of(Wallet w) {
        return new WalletView(w.id(), w.currency(), w.balance(), w.held(), w.available(), w.createdAt());
    }
}
