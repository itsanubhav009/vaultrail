package dev.vaultrail.config;

public enum LockingMode {
    /** Lock the rows first (SELECT ... FOR UPDATE), then read and change them. Others wait. */
    PESSIMISTIC,
    /** Read without locking and check the version when writing. The loser starts again. */
    OPTIMISTIC
}
