package dev.vaultrail.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.vaultrail.common.ApiException;
import dev.vaultrail.common.ErrorCode;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class PaymentTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant DEADLINE = NOW.plusSeconds(60);

    /** Which actions each state allows. This table is the state machine. */
    @ParameterizedTest
    @CsvSource({
        "AUTHORIZED,         true,  true,  true,  false",
        "CAPTURED,           false, false, false, true",
        "PARTIALLY_REFUNDED, false, false, false, true",
        "REFUNDED,           false, false, false, false",
        "VOIDED,             false, false, false, false",
        "EXPIRED,            false, false, false, false",
    })
    void allowedTransitions(PaymentStatus state, boolean capture, boolean cancel, boolean expire, boolean refund) {
        assertAllowed(state, capture, p -> p.capture(100, NOW));
        assertAllowed(state, cancel, Payment::cancel);
        assertAllowed(state, expire, p -> p.expire(DEADLINE));
        assertAllowed(state, refund, p -> p.refund(1));
    }

    @Test
    void theDeadlineIsExclusive() {
        payment().capture(100, DEADLINE.minusNanos(1));

        assertRefused(ErrorCode.INVALID_PAYMENT_STATE, () -> payment().capture(100, DEADLINE));
        assertThatThrownBy(() -> payment().expire(DEADLINE.minusNanos(1))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void amountsStayWithinTheirLimits() {
        assertRefused(ErrorCode.CAPTURE_TOO_LARGE, () -> payment().capture(101, NOW));

        Payment captured = payment();
        captured.capture(80, NOW);
        captured.refund(30);
        assertRefused(ErrorCode.REFUND_TOO_LARGE, () -> captured.refund(51));
        assertThat(captured.refunded()).isEqualTo(30);
        captured.refund(50);
        assertThat(captured.status()).isEqualTo(PaymentStatus.REFUNDED);
    }

    @Test
    void amountsArePositive() {
        assertThatThrownBy(() -> new Payment(UUID.randomUUID(), UUID.randomUUID(), "INR", 0, NOW, DEADLINE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> payment().capture(0, NOW)).isInstanceOf(IllegalArgumentException.class);
        Payment captured = in(PaymentStatus.CAPTURED);
        assertThatThrownBy(() -> captured.refund(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    private static void assertAllowed(PaymentStatus state, boolean allowed, Consumer<Payment> action) {
        Payment payment = in(state);
        if (allowed) {
            action.accept(payment);
            assertThat(payment.status()).isNotEqualTo(PaymentStatus.AUTHORIZED);
        } else {
            assertRefused(ErrorCode.INVALID_PAYMENT_STATE, () -> action.accept(payment));
            assertThat(payment.status()).isEqualTo(state);
        }
    }

    private static void assertRefused(ErrorCode code, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code())
                .isEqualTo(code));
    }

    private static Payment payment() {
        return new Payment(UUID.randomUUID(), UUID.randomUUID(), "INR", 100, NOW, DEADLINE);
    }

    private static Payment in(PaymentStatus state) {
        Payment payment = payment();
        switch (state) {
            case AUTHORIZED -> {}
            case CAPTURED -> payment.capture(100, NOW);
            case PARTIALLY_REFUNDED -> {
                payment.capture(100, NOW);
                payment.refund(40);
            }
            case REFUNDED -> {
                payment.capture(100, NOW);
                payment.refund(100);
            }
            case VOIDED -> payment.cancel();
            case EXPIRED -> payment.expire(DEADLINE);
        }
        return payment;
    }
}
