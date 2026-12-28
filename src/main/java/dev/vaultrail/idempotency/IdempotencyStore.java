package dev.vaultrail.idempotency;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The idempotency keys in Postgres, which are the truth. Redis only holds copies. */
@Repository
public class IdempotencyStore {
    private final JdbcClient jdbc;

    IdempotencyStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Claims the key for the current transaction; false if it is already used.
     *
     * <p>If another transaction has claimed it and not finished, Postgres makes this INSERT wait. If
     * that one commits we get false and its response is readable; if it rolls back we get true.
     */
    boolean claim(UUID userId, String key, String operation, String requestHash) {
        return jdbc.sql(
                                """
                        INSERT INTO idempotency_keys (user_id, idem_key, operation, request_hash)
                        VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING""")
                        .params(userId, key, operation, requestHash)
                        .update()
                == 1;
    }

    void saveResponse(UUID userId, String key, int status, String body) {
        jdbc.sql("UPDATE idempotency_keys SET status_code = ?, response_body = ? WHERE user_id = ? AND idem_key = ?")
                .params(status, body, userId, key)
                .update();
    }

    Optional<StoredResponse> find(UUID userId, String key) {
        return jdbc.sql(
                        """
                        SELECT request_hash, status_code, response_body
                          FROM idempotency_keys WHERE user_id = ? AND idem_key = ?""")
                .params(userId, key)
                .query((rs, n) -> new StoredResponse(rs.getString(1), rs.getInt(2), rs.getString(3)))
                .optional();
    }

    public int deleteOlderThan(Instant cutoff) {
        return jdbc.sql("DELETE FROM idempotency_keys WHERE created_at < ?")
                .param(cutoff.atOffset(ZoneOffset.UTC))
                .update();
    }
}
