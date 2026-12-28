package dev.vaultrail.wallet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.vaultrail.common.ApiException;
import dev.vaultrail.common.ErrorCode;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class WalletTest {
    private final UUID owner = UUID.randomUUID();
    private final Wallet wallet = Wallet.ofUser(owner, "INR", Instant.EPOCH);

    @Test
    void heldMoneyIsNotAvailable() {
        wallet.apply(1_000);
        wallet.hold(700);

        assertThat(wallet.balance()).isEqualTo(1_000);
        assertThat(wallet.available()).isEqualTo(300);
        assertInsufficient(() -> wallet.apply(-301));
        assertInsufficient(() -> wallet.hold(301));
        wallet.apply(-300);
        assertThat(wallet.available()).isZero();
    }

    @Test
    void releasingAHoldMakesTheMoneyAvailableAgain() {
        wallet.apply(1_000);
        wallet.hold(700);
        wallet.releaseHold(700);

        assertThat(wallet.held()).isZero();
        assertThat(wallet.available()).isEqualTo(1_000);
        assertThatThrownBy(() -> wallet.releaseHold(1)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void onlyTheExternalWalletGoesNegative() {
        assertInsufficient(() -> wallet.apply(-1));

        Wallet external = Wallet.external("INR", Instant.EPOCH);
        external.apply(-500);
        assertThat(external.balance()).isEqualTo(-500);
        assertThat(external.isOwnedBy(owner)).isFalse();
    }

    @Test
    void overflowIsAnErrorAndNotANegativeBalance() {
        wallet.apply(Long.MAX_VALUE);

        assertThatThrownBy(() -> wallet.apply(1)).isInstanceOf(ArithmeticException.class);
        assertThat(wallet.balance()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void holdsArePositive() {
        assertThatThrownBy(() -> wallet.hold(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> wallet.hold(-5)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> wallet.releaseHold(-5)).isInstanceOf(IllegalArgumentException.class);
    }

    private static void assertInsufficient(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code())
                .isEqualTo(ErrorCode.INSUFFICIENT_FUNDS));
    }
}
