package dev.vaultrail.payment;

/**
 * <pre>
 * AUTHORIZED -> CAPTURED -> PARTIALLY_REFUNDED -> REFUNDED
 *            -> VOIDED      (CAPTURED can also go straight to REFUNDED)
 *            -> EXPIRED
 * </pre>
 */
public enum PaymentStatus {
    AUTHORIZED,
    CAPTURED,
    PARTIALLY_REFUNDED,
    REFUNDED,
    VOIDED,
    EXPIRED;

    public boolean isRefundable() {
        return this == CAPTURED || this == PARTIALLY_REFUNDED;
    }
}
