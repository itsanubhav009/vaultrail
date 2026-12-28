package dev.vaultrail.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Stores an event in the same transaction as the change it describes. Publishing straight to Redis
 * from there would announce changes that later roll back, or lose events of changes that commit.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class Outbox {
    private final JdbcClient jdbc;
    private final ObjectMapper json;

    Outbox(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public void append(String type, UUID aggregateId, Map<String, ?> payload) {
        try {
            jdbc.sql("INSERT INTO outbox_events (type, aggregate_id, payload) VALUES (?, ?, ?)")
                    .params(type, aggregateId, json.writeValueAsString(payload))
                    .update();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
