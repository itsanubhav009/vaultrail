package dev.vaultrail.common;

import org.springframework.http.HttpStatus;

/** Every business error the API can return, with its HTTP status. */
public enum ErrorCode {
    INVALID_IDEMPOTENCY_KEY(HttpStatus.BAD_REQUEST, "Invalid idempotency key"),
    INVALID_PASSWORD(HttpStatus.BAD_REQUEST, "Invalid password"),
    BAD_CREDENTIALS(HttpStatus.UNAUTHORIZED, "Bad credentials"),
    NOT_ALLOWED(HttpStatus.FORBIDDEN, "Not allowed"),
    NOT_FOUND(HttpStatus.NOT_FOUND, "Not found"),
    EMAIL_TAKEN(HttpStatus.CONFLICT, "Email already registered"),
    WALLET_EXISTS(HttpStatus.CONFLICT, "Wallet already exists"),
    INVALID_PAYMENT_STATE(HttpStatus.CONFLICT, "Invalid payment state"),
    IDEMPOTENCY_KEY_REUSED(HttpStatus.UNPROCESSABLE_ENTITY, "Idempotency key reused"),
    INSUFFICIENT_FUNDS(HttpStatus.UNPROCESSABLE_ENTITY, "Insufficient funds"),
    UNSUPPORTED_CURRENCY(HttpStatus.UNPROCESSABLE_ENTITY, "Unsupported currency"),
    CURRENCY_MISMATCH(HttpStatus.UNPROCESSABLE_ENTITY, "Currency mismatch"),
    SAME_WALLET(HttpStatus.UNPROCESSABLE_ENTITY, "Same wallet"),
    CAPTURE_TOO_LARGE(HttpStatus.UNPROCESSABLE_ENTITY, "Capture exceeds authorization"),
    REFUND_TOO_LARGE(HttpStatus.UNPROCESSABLE_ENTITY, "Refund exceeds captured amount");

    private final HttpStatus status;
    private final String title;

    ErrorCode(HttpStatus status, String title) {
        this.status = status;
        this.title = title;
    }

    public HttpStatus status() {
        return status;
    }

    public String title() {
        return title;
    }
}
