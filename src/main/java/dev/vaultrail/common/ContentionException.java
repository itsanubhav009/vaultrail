package dev.vaultrail.common;

/** Too many others want the same rows right now. Nothing was changed; the same request can be sent again. */
public class ContentionException extends RuntimeException {
    public ContentionException(String detail, Throwable cause) {
        super(detail, cause);
    }
}
