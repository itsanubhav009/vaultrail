package dev.vaultrail.idempotency;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/** What an idempotent request answers with: a fresh result, or the stored one again. */
public record Reply(int status, String body, boolean replayed) {
    public static final String REPLAYED_HEADER = "Idempotent-Replayed";

    public ResponseEntity<String> toResponse() {
        ResponseEntity.BodyBuilder response = ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON);
        if (replayed) {
            response.header(REPLAYED_HEADER, "true");
        }
        return response.body(body);
    }
}
