package dev.vaultrail.payment;

import dev.vaultrail.common.ApiException;
import dev.vaultrail.common.ErrorCode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.UUID;

/** A payment and its state machine. Moving the money is PaymentService's job. */
@Entity
@Table(name = "payments")
class Payment {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(nullable = false, updatable = false)
    private UUID payerWalletId;

    @Column(nullable = false, updatable = false)
    private UUID payeeWalletId;

    @Column(nullable = false, updatable = false, length = 3)
    private String currency;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private PaymentStatus status;

    @Column(name = "authorized_minor", nullable = false, updatable = false)
    private long authorized;

    @Column(name = "captured_minor", nullable = false)
    private long captured;

    @Column(name = "refunded_minor", nullable = false)
    private long refunded;

    @Column(nullable = false, updatable = false)
    private Instant expiresAt;

    @Version
    private long version;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    protected Payment() {}

    Payment(UUID payerWalletId, UUID payeeWalletId, String currency, long amount, Instant now, Instant expiresAt) {
        if (amount <= 0) {
            throw new IllegalArgumentException("amount must be positive");
        }
        this.payerWalletId = payerWalletId;
        this.payeeWalletId = payeeWalletId;
        this.currency = currency;
        this.authorized = amount;
        this.status = PaymentStatus.AUTHORIZED;
        this.createdAt = now;
        this.expiresAt = expiresAt;
    }

    /** Captures once, all or part of the authorized amount. The rest of the hold is given back. */
    void capture(long amount, Instant now) {
        requireAuthorized("captured");
        // The expiry job may not have reached this payment yet. The deadline counts, not the job.
        if (isPastDeadline(now)) {
            throw new ApiException(ErrorCode.INVALID_PAYMENT_STATE, "The authorization expired at " + expiresAt + ".");
        }
        if (amount <= 0) {
            throw new IllegalArgumentException("amount must be positive");
        }
        if (amount > authorized) {
            throw new ApiException(ErrorCode.CAPTURE_TOO_LARGE, "Only " + authorized + " was authorized.");
        }
        captured = amount;
        status = PaymentStatus.CAPTURED;
    }

    void cancel() {
        requireAuthorized("voided");
        status = PaymentStatus.VOIDED;
    }

    void expire(Instant now) {
        requireAuthorized("expired");
        if (!isPastDeadline(now)) {
            throw new IllegalStateException("payment " + id + " is valid until " + expiresAt);
        }
        status = PaymentStatus.EXPIRED;
    }

    void refund(long amount) {
        if (!status.isRefundable()) {
            throw new ApiException(
                    ErrorCode.INVALID_PAYMENT_STATE, "A payment that is " + status + " cannot be refunded.");
        }
        if (amount <= 0) {
            throw new IllegalArgumentException("amount must be positive");
        }
        if (amount > captured - refunded) {
            throw new ApiException(
                    ErrorCode.REFUND_TOO_LARGE, "Only " + (captured - refunded) + " can still be refunded.");
        }
        refunded += amount;
        status = refunded == captured ? PaymentStatus.REFUNDED : PaymentStatus.PARTIALLY_REFUNDED;
    }

    private boolean isPastDeadline(Instant now) {
        return !now.isBefore(expiresAt);
    }

    private void requireAuthorized(String action) {
        if (status != PaymentStatus.AUTHORIZED) {
            throw new ApiException(
                    ErrorCode.INVALID_PAYMENT_STATE, "A payment that is " + status + " cannot be " + action + ".");
        }
    }

    UUID id() {
        return id;
    }

    UUID payerWalletId() {
        return payerWalletId;
    }

    UUID payeeWalletId() {
        return payeeWalletId;
    }

    String currency() {
        return currency;
    }

    PaymentStatus status() {
        return status;
    }

    long authorized() {
        return authorized;
    }

    long captured() {
        return captured;
    }

    long refunded() {
        return refunded;
    }

    Instant expiresAt() {
        return expiresAt;
    }

    Instant createdAt() {
        return createdAt;
    }
}
