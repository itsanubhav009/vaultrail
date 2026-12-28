package dev.vaultrail.idempotency;

/** The response to a committed request, kept as the exact text that was sent the first time. */
public record StoredResponse(String requestHash, int status, String body) {}
