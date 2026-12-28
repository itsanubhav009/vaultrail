package dev.vaultrail.common;

public final class Limits {
    /** One operation moves at most this many minor units, which keeps sums far away from overflow. */
    public static final long MAX_AMOUNT = 1_000_000_000_000L;

    private Limits() {}
}
