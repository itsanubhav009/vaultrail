package dev.vaultrail.wallet;

public enum WalletKind {
    USER,
    /** The outside world, one per currency. Its negative balance is the money users hold here. */
    EXTERNAL
}
