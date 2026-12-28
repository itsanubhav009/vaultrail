package dev.vaultrail.idempotency;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.vaultrail.config.VaultrailProperties;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Copies of committed responses in Redis, so that a repeated request usually needs no database
 * transaction. A miss, an error and a dead Redis all mean the same thing: ask Postgres.
 */
@Component
class ReplayCache {
    private static final Logger log = LoggerFactory.getLogger(ReplayCache.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final VaultrailProperties.Idempotency config;
    private final MeterRegistry meters;
    /**
     * After a failure Redis is left alone until this System.nanoTime(), so that a Redis which hangs
     * costs one timeout per cooldown and not one per request.
     */
    private volatile long skipUntil = System.nanoTime();

    ReplayCache(StringRedisTemplate redis, ObjectMapper json, VaultrailProperties properties, MeterRegistry meters) {
        this.redis = redis;
        this.json = json;
        this.config = properties.idempotency();
        this.meters = meters;
    }

    Optional<StoredResponse> find(UUID userId, String key) {
        if (coolingDown()) {
            return Optional.empty();
        }
        try {
            String value = redis.opsForValue().get(redisKey(userId, key));
            return value == null ? Optional.empty() : Optional.of(json.readValue(value, StoredResponse.class));
        } catch (DataAccessException | JsonProcessingException e) {
            failed(e);
            return Optional.empty();
        }
    }

    /** Only call this after the database commit: a cached response must never describe a rolled-back one. */
    void put(UUID userId, String key, StoredResponse response) {
        if (coolingDown()) {
            return;
        }
        try {
            redis.opsForValue().set(redisKey(userId, key), json.writeValueAsString(response), config.cacheTtl());
        } catch (DataAccessException | JsonProcessingException e) {
            failed(e);
        }
    }

    static String redisKey(UUID userId, String key) {
        return "vaultrail:idem:" + userId + ":" + key;
    }

    private boolean coolingDown() {
        return System.nanoTime() - skipUntil < 0;
    }

    private void failed(Exception e) {
        skipUntil = System.nanoTime() + config.cacheCooldown().toNanos();
        meters.counter("vaultrail.replay.cache.errors").increment();
        log.warn("replay cache unavailable, using Postgres: {}", e.toString());
    }
}
