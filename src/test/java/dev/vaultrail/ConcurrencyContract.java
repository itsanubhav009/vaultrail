package dev.vaultrail;

import static dev.vaultrail.support.ApiClient.payment;
import static dev.vaultrail.support.ApiClient.transfer;
import static org.assertj.core.api.Assertions.assertThat;

import dev.vaultrail.payment.HoldExpiryJob;
import dev.vaultrail.support.ApiClient;
import dev.vaultrail.support.ApiClient.Response;
import dev.vaultrail.support.IntegrationTest;
import dev.vaultrail.support.Simultaneously;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** What must hold under concurrency, whichever locking mode is configured. Run once per mode. */
abstract class ConcurrencyContract extends IntegrationTest {
    private static final String TRANSFERS = "/api/v1/transfers";
    private static final String PAYMENTS = "/api/v1/payments";

    @Autowired
    private HoldExpiryJob expiryJob;

    @Autowired
    private PlatformTransactionManager transactions;

    @Autowired
    private JdbcClient serviceJdbc;

    @Test
    void onlyTheTransfersTheWalletCanFundSucceed() {
        ApiClient sender = newUser();
        UUID from = sender.openWallet("INR", 10_000);
        UUID to = newUser().openWallet("INR");

        List<Response> responses =
                Simultaneously.run(250, i -> sender.payUntilDecided(TRANSFERS, transfer(from, to, 100)));

        assertThat(outcomes(responses)).isEqualTo(Map.of("201", 100L, "INSUFFICIENT_FUNDS", 150L));
        assertThat(balance(from)).isZero();
        assertThat(balance(to)).isEqualTo(10_000);
        assertThat(entries(to)).isEqualTo(100);
        assertReconciles();
        assertHowConflictsWereHandled();
    }

    /** The two modes must differ here, or the property would not be doing anything. */
    protected abstract void assertHowConflictsWereHandled();

    @Test
    void oppositeTransfersDoNotDeadlock() {
        ApiClient a = newUser();
        ApiClient b = newUser();
        UUID walletA = a.openWallet("INR", 50_000);
        UUID walletB = b.openWallet("INR", 50_000);
        double deadlocksBefore = metric("vaultrail.tx.conflicts", "reason", "deadlock");

        List<Response> responses = Simultaneously.run(
                200,
                i -> i % 2 == 0
                        ? a.payUntilDecided(TRANSFERS, transfer(walletA, walletB, 70))
                        : b.payUntilDecided(TRANSFERS, transfer(walletB, walletA, 30)));

        assertThat(outcomes(responses)).isEqualTo(Map.of("201", 200L));
        assertThat(balance(walletA)).isEqualTo(50_000 - 100 * 70 + 100 * 30);
        assertThat(balance(walletB)).isEqualTo(50_000 + 100 * 70 - 100 * 30);
        assertThat(metric("vaultrail.tx.conflicts", "reason", "deadlock")).isEqualTo(deadlocksBefore);
        assertReconciles();
    }

    @Test
    void simultaneousCopiesOfOneRequestMoveMoneyOnce() {
        ApiClient sender = newUser();
        UUID from = sender.openWallet("INR", 10_000);
        UUID to = newUser().openWallet("INR");
        String key = UUID.randomUUID().toString();

        List<Response> responses = Simultaneously.run(50, i -> sender.pay(key, TRANSFERS, transfer(from, to, 1_000)));

        assertThat(outcomes(responses)).isEqualTo(Map.of("201", 50L));
        assertThat(responses.stream().filter(r -> !r.isReplay())).hasSize(1);
        assertThat(responses.stream().map(Response::text).distinct()).hasSize(1);
        assertThat(balance(from)).isEqualTo(9_000);
        assertThat(entries(to)).isEqualTo(1);
        assertReconciles();
    }

    @Test
    void aHoldCannotReserveMoneyTwice() {
        ApiClient payer = newUser();
        UUID from = payer.openWallet("INR", 1_000);
        UUID to = newUser().openWallet("INR");

        // Holds and transfers compete for the same money.
        List<Response> responses = Simultaneously.run(
                40,
                i -> i % 2 == 0
                        ? payer.payUntilDecided(PAYMENTS, payment(from, to, 100))
                        : payer.payUntilDecided(TRANSFERS, transfer(from, to, 100)));

        assertThat(outcomes(responses)).isEqualTo(Map.of("201", 10L, "INSUFFICIENT_FUNDS", 30L));
        assertThat(balance(from)).isEqualTo(held(from));
        assertThat(balance(from) + balance(to)).isEqualTo(1_000);
        assertReconciles();
    }

    @Test
    void aPaymentIsCapturedOnce() {
        ApiClient payer = newUser();
        ApiClient payee = newUser();
        UUID from = payer.openWallet("INR", 50_000);
        UUID to = payee.openWallet("INR");

        // Several rounds, because one of the ways to get this wrong shows up only now and then: reading
        // the payment before the winner commits and the wallets after it.
        for (int round = 1; round <= 40; round++) {
            UUID id = payer.pay(PAYMENTS, payment(from, to, 1_000)).id();

            // Every request has its own key, so only the state machine and the locks stand in the way.
            List<Response> responses =
                    Simultaneously.run(30, i -> payee.payUntilDecided(PAYMENTS + "/" + id + "/capture", Map.of()));

            assertThat(outcomes(responses)).isEqualTo(Map.of("200", 1L, "INVALID_PAYMENT_STATE", 29L));
            assertThat(balance(from)).isEqualTo(50_000 - round * 1_000);
            assertThat(held(from)).isZero();
            assertThat(balance(to)).isEqualTo(round * 1_000);
        }
        assertReconciles();
    }

    @Test
    void refundsNeverExceedTheCapture() {
        ApiClient payer = newUser();
        ApiClient payee = newUser();
        UUID from = payer.openWallet("INR", 1_000);
        // Enough money of its own to pay too much back, if the limit did not hold.
        UUID to = payee.openWallet("INR", 50_000);
        UUID id = payer.pay(PAYMENTS, payment(from, to, 1_000)).id();
        assertThat(payee.pay(PAYMENTS + "/" + id + "/capture", Map.of()).status())
                .isEqualTo(200);

        List<Response> responses = Simultaneously.run(
                40, i -> payee.payUntilDecided(PAYMENTS + "/" + id + "/refunds", Map.of("amountMinor", 100)));

        Map<String, Long> outcomes = outcomes(responses);
        assertThat(outcomes.remove("201")).isEqualTo(10);
        // Once everything is refunded the state refuses, not the amount.
        assertThat(outcomes).isEqualTo(Map.of("INVALID_PAYMENT_STATE", 30L));
        assertThat(balance(from)).isEqualTo(1_000);
        assertThat(balance(to)).isEqualTo(50_000);
        assertReconciles();
    }

    @Test
    void captureVoidAndExpiryRaceHasOneWinner() {
        ApiClient payer = newUser();
        ApiClient payee = newUser();
        UUID from = payer.openWallet("INR", 100_000);
        UUID to = payee.openWallet("INR");

        for (int round = 0; round < 15; round++) {
            UUID id = payer.pay(PAYMENTS, payment(from, to, 1_000)).id();
            long before = balance(to);

            List<Object> results = Simultaneously.run(3, i -> switch (i) {
                case 0 -> payee.payUntilDecided(PAYMENTS + "/" + id + "/capture", Map.of());
                case 1 -> payee.payUntilDecided(PAYMENTS + "/" + id + "/void", Map.of());
                // The deadline passes while the other two are on their way.
                default -> {
                    sql.sql("UPDATE payments SET expires_at = now() WHERE id = ?")
                            .param(id)
                            .update();
                    yield expiryJob.run();
                }
            });

            long winners = results.stream()
                    .filter(r -> r instanceof Response response ? response.status() == 200 : (int) r > 0)
                    .count();
            String status = sql.sql("SELECT status FROM payments WHERE id = ?")
                    .param(id)
                    .query(String.class)
                    .single();
            // The job may skip a payment that a losing request still has locked; its next run gets it.
            if (status.equals("AUTHORIZED")) {
                assertThat(winners).isZero();
                assertThat(expiryJob.run()).isEqualTo(1);
            } else {
                assertThat(winners).isEqualTo(1);
            }
            assertThat(balance(to)).isEqualTo(before + (status.equals("CAPTURED") ? 1_000 : 0));
            assertThat(held(from)).isZero();
        }
        assertReconciles();
    }

    @Test
    void aRowThatStaysLockedGivesA503AndChangesNothing() {
        ApiClient sender = newUser();
        UUID from = sender.openWallet("INR", 1_000);
        UUID to = newUser().openWallet("INR");
        String key = UUID.randomUUID().toString();

        Response blocked = new TransactionTemplate(transactions).execute(status -> {
            serviceJdbc
                    .sql("SELECT 1 FROM wallets WHERE id = ? FOR UPDATE")
                    .param(from)
                    .query(Integer.class)
                    .single();
            return sender.pay(key, TRANSFERS, transfer(from, to, 100));
        });

        assertThat(blocked.status()).isEqualTo(503);
        assertThat(blocked.code()).isEqualTo("CONTENTION");
        assertThat(blocked.headers().firstValue("Retry-After")).contains("1");
        assertThat(balance(from)).isEqualTo(1_000);

        // The key was rolled back with everything else, so the same request can still succeed.
        Response retried = sender.pay(key, TRANSFERS, transfer(from, to, 100));
        assertThat(retried.status()).isEqualTo(201);
        assertThat(retried.isReplay()).isFalse();
        assertThat(balance(from)).isEqualTo(900);
    }

    /** Counts responses by error code, or by status when they succeeded. */
    private static Map<String, Long> outcomes(List<Response> responses) {
        return responses.stream()
                .collect(Collectors.groupingBy(
                        r -> r.status() < 300 ? String.valueOf(r.status()) : r.code(), Collectors.counting()));
    }
}
