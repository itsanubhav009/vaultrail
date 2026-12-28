package dev.vaultrail;

import static dev.vaultrail.support.ApiClient.payment;
import static org.assertj.core.api.Assertions.assertThat;

import dev.vaultrail.payment.HoldExpiryJob;
import dev.vaultrail.support.ApiClient;
import dev.vaultrail.support.ApiClient.Response;
import dev.vaultrail.support.IntegrationTest;
import dev.vaultrail.support.Simultaneously;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class PaymentIT extends IntegrationTest {
    private static final String PAYMENTS = "/api/v1/payments";

    @Autowired
    private HoldExpiryJob expiryJob;

    private ApiClient payer;
    private ApiClient payee;
    private UUID from;
    private UUID to;

    @BeforeEach
    void wallets() {
        payer = newUser();
        payee = newUser();
        from = payer.openWallet("INR", 1_000);
        to = payee.openWallet("INR");
    }

    @AfterEach
    void ledgerIsStillRight() {
        assertReconciles();
    }

    @Test
    void anAuthorizationReservesMoneyWithoutMovingIt() {
        Response authorized = payer.pay(PAYMENTS, payment(from, to, 700));

        assertThat(authorized.status()).isEqualTo(201);
        assertThat(authorized.json().path("status").asText()).isEqualTo("AUTHORIZED");
        Response wallet = payer.get("/api/v1/wallets/" + from);
        assertThat(wallet.json().path("balanceMinor").asLong()).isEqualTo(1_000);
        assertThat(wallet.json().path("heldMinor").asLong()).isEqualTo(700);
        assertThat(wallet.json().path("availableMinor").asLong()).isEqualTo(300);
        assertThat(entries(to)).isZero();
        assertThat(payer.pay("/api/v1/transfers", ApiClient.transfer(from, to, 301))
                        .code())
                .isEqualTo("INSUFFICIENT_FUNDS");
    }

    @Test
    void aPartialCaptureGivesTheRestOfTheHoldBack() {
        UUID id = authorize(700);

        Response captured = payee.pay(PAYMENTS + "/" + id + "/capture", Map.of("amountMinor", 450));

        assertThat(captured.status()).isEqualTo(200);
        assertThat(captured.json().path("status").asText()).isEqualTo("CAPTURED");
        assertThat(captured.json().path("capturedMinor").asLong()).isEqualTo(450);
        assertThat(balance(from)).isEqualTo(550);
        assertThat(held(from)).isZero();
        assertThat(balance(to)).isEqualTo(450);
    }

    @Test
    void aCaptureCannotExceedTheAuthorization() {
        UUID id = authorize(700);

        assertThat(payee.pay(PAYMENTS + "/" + id + "/capture", Map.of("amountMinor", 701))
                        .code())
                .isEqualTo("CAPTURE_TOO_LARGE");
        assertThat(held(from)).isEqualTo(700);
    }

    @Test
    void refundsAreNewTransactionsThatNameTheCapture() {
        UUID id = capture(1_000);

        Response first = refund(id, 300);
        Response second = refund(id, 700);
        Response third = refund(id, 1);

        assertThat(first.status()).isEqualTo(201);
        assertThat(first.json().path("status").asText()).isEqualTo("PARTIALLY_REFUNDED");
        assertThat(second.json().path("status").asText()).isEqualTo("REFUNDED");
        assertThat(third.code()).isEqualTo("INVALID_PAYMENT_STATE");
        assertThat(balance(from)).isEqualTo(1_000);
        assertThat(sql.sql(
                                """
                                SELECT count(*) FROM ledger_transactions r JOIN ledger_transactions c
                                    ON c.id = r.original_transaction_id
                                 WHERE r.payment_id = ? AND r.type = 'REFUND' AND c.type = 'CAPTURE'
                                   AND c.payment_id = r.payment_id""")
                        .param(id)
                        .query(Long.class)
                        .single())
                .isEqualTo(2);
    }

    @Test
    void aRefundLargerThanWhatIsLeftIsRefused() {
        UUID id = capture(1_000);
        refund(id, 600);

        assertThat(refund(id, 401).code()).isEqualTo("REFUND_TOO_LARGE");
        assertThat(balance(from)).isEqualTo(600);
    }

    @Test
    void aRefundNeedsMoneyInThePayeesWallet() {
        UUID id = capture(1_000);
        UUID elsewhere = newUser().openWallet("INR");
        payee.pay("/api/v1/transfers", ApiClient.transfer(to, elsewhere, 900));

        assertThat(refund(id, 500).code()).isEqualTo("INSUFFICIENT_FUNDS");
        // The payment row was rolled back together with the money.
        assertThat(payee.get(PAYMENTS + "/" + id).json().path("refundedMinor").asLong())
                .isZero();
    }

    @Test
    void aVoidReleasesTheHoldAndIsFinal() {
        UUID id = authorize(700);

        Response voided = payee.pay(PAYMENTS + "/" + id + "/void", "");

        assertThat(voided.json().path("status").asText()).isEqualTo("VOIDED");
        assertThat(held(from)).isZero();
        assertThat(balance(from)).isEqualTo(1_000);
        assertThat(payee.pay(PAYMENTS + "/" + id + "/capture", "").code()).isEqualTo("INVALID_PAYMENT_STATE");
        assertThat(refund(id, 1).code()).isEqualTo("INVALID_PAYMENT_STATE");
    }

    @Test
    void aHoldPastItsDeadlineCannotBeCapturedEvenBeforeTheJobRuns() {
        UUID id = authorize(700);
        passDeadline(id);

        assertThat(payee.pay(PAYMENTS + "/" + id + "/capture", "").code()).isEqualTo("INVALID_PAYMENT_STATE");
        assertThat(held(from)).isEqualTo(700);

        assertThat(expiryJob.run()).isEqualTo(1);
        assertThat(payee.get(PAYMENTS + "/" + id).json().path("status").asText())
                .isEqualTo("EXPIRED");
        assertThat(held(from)).isZero();
        assertThat(expiryJob.run()).isZero();
    }

    @Test
    void twoExpiryJobsShareTheWork() {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            ids.add(authorize(10));
        }
        ids.forEach(this::passDeadline);
        UUID stillValid = authorize(10);

        List<Integer> released = Simultaneously.run(4, i -> expiryJob.run());
        // A job skips what another one has locked; anything left belongs to the next run.
        int leftOver = expiryJob.run();

        assertThat(released.stream().mapToInt(Integer::intValue).sum() + leftOver)
                .isEqualTo(40);
        assertThat(held(from)).isEqualTo(10);
        assertThat(payer.get(PAYMENTS + "/" + stillValid).json().path("status").asText())
                .isEqualTo("AUTHORIZED");
    }

    @Test
    void onlyThePayeeActsAndOnlyThePartiesSee() {
        UUID id = authorize(700);
        ApiClient stranger = newUser();

        for (String action : List.of("/capture", "/void")) {
            assertThat(payer.pay(PAYMENTS + "/" + id + action, "").status()).isEqualTo(403);
            assertThat(stranger.pay(PAYMENTS + "/" + id + action, "").status()).isEqualTo(404);
        }
        assertThat(payer.pay(PAYMENTS + "/" + id + "/refunds", Map.of("amountMinor", 1))
                        .status())
                .isEqualTo(403);
        assertThat(payer.get(PAYMENTS + "/" + id).status()).isEqualTo(200);
        assertThat(payee.get(PAYMENTS + "/" + id).status()).isEqualTo(200);
        assertThat(stranger.get(PAYMENTS + "/" + id).status()).isEqualTo(404);
        assertThat(payee.pay(PAYMENTS + "/" + UUID.randomUUID() + "/capture", "")
                        .status())
                .isEqualTo(404);
        assertThat(held(from)).isEqualTo(700);
    }

    @Test
    void aPaymentNeedsTwoWalletsOfOneCurrency() {
        UUID dollars = payee.openWallet("USD");

        assertThat(payer.pay(PAYMENTS, payment(from, from, 1)).code()).isEqualTo("SAME_WALLET");
        assertThat(payer.pay(PAYMENTS, payment(from, dollars, 1)).code()).isEqualTo("CURRENCY_MISMATCH");
        assertThat(payer.pay(PAYMENTS, payment(from, to, 1_001)).code()).isEqualTo("INSUFFICIENT_FUNDS");
    }

    private UUID authorize(long amount) {
        Response response = payer.pay(PAYMENTS, payment(from, to, amount));
        assertThat(response.status()).isEqualTo(201);
        return response.id();
    }

    private UUID capture(long amount) {
        UUID id = authorize(amount);
        assertThat(payee.pay(PAYMENTS + "/" + id + "/capture", "").status()).isEqualTo(200);
        return id;
    }

    private Response refund(UUID id, long amount) {
        return payee.pay(PAYMENTS + "/" + id + "/refunds", Map.of("amountMinor", amount));
    }

    private void passDeadline(UUID id) {
        sql.sql("UPDATE payments SET expires_at = now() - interval '1 second' WHERE id = ?")
                .param(id)
                .update();
    }
}
