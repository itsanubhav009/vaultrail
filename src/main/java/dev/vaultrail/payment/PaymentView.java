package dev.vaultrail.payment;

import java.time.Instant;
import java.util.UUID;

/** Both parties see the payment; neither sees the other's balance. */
record PaymentView(
        UUID id,
        PaymentStatus status,
        UUID payerWalletId,
        UUID payeeWalletId,
        String currency,
        long authorizedMinor,
        long capturedMinor,
        long refundedMinor,
        Instant expiresAt,
        Instant createdAt) {
    static PaymentView of(Payment p) {
        return new PaymentView(
                p.id(),
                p.status(),
                p.payerWalletId(),
                p.payeeWalletId(),
                p.currency(),
                p.authorized(),
                p.captured(),
                p.refunded(),
                p.expiresAt(),
                p.createdAt());
    }
}
