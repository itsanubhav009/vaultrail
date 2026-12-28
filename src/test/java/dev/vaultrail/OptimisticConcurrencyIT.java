package dev.vaultrail;

import static org.assertj.core.api.Assertions.assertThat;

import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = "vaultrail.locking=OPTIMISTIC")
class OptimisticConcurrencyIT extends ConcurrencyContract {
    @Override
    protected void assertHowConflictsWereHandled() {
        assertThat(metric("vaultrail.tx.conflicts", "reason", "version")).isPositive();
    }
}
