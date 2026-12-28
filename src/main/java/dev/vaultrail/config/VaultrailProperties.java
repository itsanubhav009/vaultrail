package dev.vaultrail.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@ConfigurationProperties("vaultrail")
@Validated
public record VaultrailProperties(
        @NotNull LockingMode locking,
        @NotNull @Valid Retry retry,
        @NotNull @Valid Jwt jwt,
        @NotNull Admin admin,
        @NotNull @Valid Payments payments,
        @NotNull @Valid Idempotency idempotency,
        @NotNull @Valid Outbox outbox) {

    public record Retry(@Min(1) int maxAttempts, @NotNull Duration baseDelay, @NotNull Duration maxDelay) {}

    public record Jwt(String secret, @NotNull Duration ttl) {
        @AssertTrue(message = "JWT_SECRET must be set to at least 32 bytes, e.g. `openssl rand -hex 32`")
        public boolean isSecretLongEnough() {
            return secret != null && secret.getBytes(StandardCharsets.UTF_8).length >= 32;
        }

        @Override
        public String toString() {
            return "Jwt[secret=<hidden>, ttl=" + ttl + "]";
        }
    }

    public record Admin(String email, String password) {
        public boolean isConfigured() {
            return email != null && !email.isBlank() && password != null && !password.isBlank();
        }

        @Override
        public String toString() {
            return "Admin[configured=" + isConfigured() + "]";
        }
    }

    public record Payments(@NotNull Duration holdTtl) {}

    public record Idempotency(
            @NotNull Duration retention, @NotNull Duration cacheTtl, @NotNull Duration cacheCooldown) {
        @AssertTrue(message = "cache-ttl must be shorter than retention, or Redis would replay a purged key")
        public boolean isCacheShorterThanRetention() {
            return cacheTtl == null || retention == null || cacheTtl.compareTo(retention) < 0;
        }
    }

    public record Outbox(
            @NotBlank String stream,
            @Min(1) int batchSize,
            @Min(1) long maxStreamLength,
            @NotNull Duration retention) {}
}
