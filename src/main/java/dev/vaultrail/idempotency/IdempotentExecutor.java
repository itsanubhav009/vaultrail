package dev.vaultrail.idempotency;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.vaultrail.common.ApiException;
import dev.vaultrail.common.ContentionException;
import dev.vaultrail.common.ErrorCode;
import dev.vaultrail.common.RetryingTransaction;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Runs a money operation at most once per (user, idempotency key).
 *
 * <p>The key is claimed in the same database transaction that moves the money, so the two commit or
 * roll back together. There is no state in which money moved and the key was not recorded.
 *
 * <p>Only successes are stored. A refused request rolled back and changed nothing, so sending it
 * again with the same key evaluates it again: after a top-up, a transfer that had failed for lack
 * of funds can succeed.
 */
@Component
public class IdempotentExecutor {
    public static final String KEY_HEADER = "Idempotency-Key";
    private static final Pattern VALID_KEY = Pattern.compile("[\\x21-\\x7e]{1,200}");

    private final RetryingTransaction transaction;
    private final IdempotencyStore store;
    private final ReplayCache cache;
    private final ObjectMapper json;
    private final MeterRegistry meters;

    IdempotentExecutor(
            RetryingTransaction transaction,
            IdempotencyStore store,
            ReplayCache cache,
            ObjectMapper json,
            MeterRegistry meters) {
        this.transaction = transaction;
        this.store = store;
        this.cache = cache;
        this.json = json;
        this.meters = meters;
    }

    /**
     * @param operation names the endpoint and its target, e.g. "capture:{paymentId}"; it is part of
     *     the request hash, so a key cannot be reused across endpoints
     * @param request the request body
     * @param work moves the money inside the transaction and returns the response body; it may run
     *     more than once, each time in a new transaction
     */
    public Reply execute(
            UUID userId, String key, String operation, Object request, HttpStatus success, Supplier<?> work) {
        if (!VALID_KEY.matcher(key).matches()) {
            throw new ApiException(
                    ErrorCode.INVALID_IDEMPOTENCY_KEY, KEY_HEADER + " must be 1 to 200 printable ASCII characters");
        }
        String hash = sha256(operation + "\n" + toJson(request));

        Optional<StoredResponse> cached = cache.find(userId, key);
        if (cached.isPresent()) {
            return replay(cached.get(), hash, "redis");
        }

        Reply reply = transaction.run(() -> {
            if (!store.claim(userId, key, operation, hash)) {
                StoredResponse stored = store.find(userId, key)
                        .orElseThrow(() -> new ContentionException("This key expired just now. Send it again.", null));
                return replay(stored, hash, "postgres");
            }
            String body = toJson(work.get());
            store.saveResponse(userId, key, success.value(), body);
            return new Reply(success.value(), body, false);
        });
        // Past this line the transaction has committed.
        if (!reply.replayed()) {
            count("executed");
        }
        cache.put(userId, key, new StoredResponse(hash, reply.status(), reply.body()));
        return reply;
    }

    private Reply replay(StoredResponse stored, String hash, String source) {
        if (!stored.requestHash().equals(hash)) {
            throw new ApiException(
                    ErrorCode.IDEMPOTENCY_KEY_REUSED, "This key was already used for a different request.");
        }
        count("replayed_" + source);
        return new Reply(stored.status(), stored.body(), true);
    }

    private void count(String outcome) {
        meters.counter("vaultrail.idempotent.requests", "outcome", outcome).increment();
    }

    private String toJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sha256(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
