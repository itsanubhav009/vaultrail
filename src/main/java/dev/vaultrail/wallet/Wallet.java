package dev.vaultrail.wallet;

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

/**
 * Money of one owner in one currency. {@code balance} is everything the ledger says the wallet
 * has; {@code held} is the part of it reserved by authorized payments; the rest is available.
 */
@Entity
@Table(name = "wallets")
public class Wallet {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(updatable = false)
    private UUID ownerId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    private WalletKind kind;

    @Column(nullable = false, updatable = false, length = 3)
    private String currency;

    @Column(name = "balance_minor", nullable = false)
    private long balance;

    @Column(name = "held_minor", nullable = false)
    private long held;

    @Version
    private long version;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    protected Wallet() {}

    private Wallet(UUID ownerId, WalletKind kind, String currency, Instant createdAt) {
        this.ownerId = ownerId;
        this.kind = kind;
        this.currency = currency;
        this.createdAt = createdAt;
    }

    public static Wallet ofUser(UUID ownerId, String currency, Instant now) {
        return new Wallet(ownerId, WalletKind.USER, currency, now);
    }

    static Wallet external(String currency, Instant now) {
        return new Wallet(null, WalletKind.EXTERNAL, currency, now);
    }

    /**
     * Changes the balance. Call it only through Ledger.post, which writes the matching entry;
     * Postgres rejects the transaction if the two disagree.
     */
    public void apply(long signedAmount) {
        if (kind == WalletKind.USER && signedAmount < 0 && available() < -signedAmount) {
            throw insufficientFunds();
        }
        balance = Math.addExact(balance, signedAmount);
    }

    /** Reserves money for an authorized payment. The balance stays; the available part shrinks. */
    public void hold(long amount) {
        requirePositive(amount);
        if (available() < amount) {
            throw insufficientFunds();
        }
        held = Math.addExact(held, amount);
    }

    public void releaseHold(long amount) {
        requirePositive(amount);
        if (amount > held) {
            throw new IllegalStateException("releasing " + amount + " but only " + held + " is held");
        }
        held -= amount;
    }

    public boolean isOwnedBy(UUID userId) {
        return userId.equals(ownerId);
    }

    public long available() {
        return balance - held;
    }

    private static void requirePositive(long amount) {
        if (amount <= 0) {
            throw new IllegalArgumentException("amount must be positive");
        }
    }

    private static ApiException insufficientFunds() {
        return new ApiException(ErrorCode.INSUFFICIENT_FUNDS, "The wallet does not have enough available funds.");
    }

    public UUID id() {
        return id;
    }

    public WalletKind kind() {
        return kind;
    }

    public String currency() {
        return currency;
    }

    public long balance() {
        return balance;
    }

    public long held() {
        return held;
    }

    public Instant createdAt() {
        return createdAt;
    }
}
