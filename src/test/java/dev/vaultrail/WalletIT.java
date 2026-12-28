package dev.vaultrail;

import static dev.vaultrail.support.ApiClient.transfer;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.vaultrail.support.ApiClient;
import dev.vaultrail.support.ApiClient.Response;
import dev.vaultrail.support.IntegrationTest;
import dev.vaultrail.support.Simultaneously;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class WalletIT extends IntegrationTest {
    @Test
    void aUserHasOneWalletPerCurrency() {
        ApiClient user = newUser();

        List<Integer> statuses = Simultaneously.run(
                8, i -> user.post("/api/v1/wallets", Map.of("currency", "INR")).status());
        user.openWallet("EUR");

        assertThat(statuses).containsOnlyOnce(201).containsOnly(201, 409);
        assertThat(user.get("/api/v1/wallets").json().findValuesAsText("currency"))
                .containsExactly("EUR", "INR");
    }

    @Test
    void currenciesAreChecked() {
        ApiClient user = newUser();

        assertThat(user.post("/api/v1/wallets", Map.of("currency", "JPY")).code())
                .isEqualTo("UNSUPPORTED_CURRENCY");
        assertThat(user.post("/api/v1/wallets", Map.of("currency", "rupees")).status())
                .isEqualTo(400);
        UUID rupees = user.openWallet("INR", 100);
        UUID dollars = newUser().openWallet("USD");
        assertThat(user.pay("/api/v1/transfers", transfer(rupees, dollars, 1)).code())
                .isEqualTo("CURRENCY_MISMATCH");
        assertThat(user.pay("/api/v1/transfers", transfer(rupees, rupees, 1)).code())
                .isEqualTo("SAME_WALLET");
    }

    @Test
    void aTopUpIsPaidForByTheExternalWallet() {
        UUID external = sql.sql("SELECT id FROM wallets WHERE kind = 'EXTERNAL' AND currency = 'EUR'")
                .query(UUID.class)
                .single();
        long before = balance(external);

        UUID wallet = newUser().openWallet("EUR", 2_500);

        assertThat(balance(wallet)).isEqualTo(2_500);
        assertThat(balance(external)).isEqualTo(before - 2_500);
        assertReconciles();
    }

    @Test
    void entriesArePagedNewestFirstAndNewOnesDoNotShiftThePages() {
        ApiClient user = newUser();
        UUID wallet = user.openWallet("INR", 1_000);
        UUID other = newUser().openWallet("INR");
        for (int i = 1; i <= 6; i++) {
            user.pay("/api/v1/transfers", transfer(wallet, other, i));
        }

        List<Long> amounts = new ArrayList<>();
        String path = "/api/v1/wallets/" + wallet + "/entries?limit=3";
        JsonNode page = user.get(path).json();
        collect(page, amounts);
        user.pay("/api/v1/transfers", transfer(wallet, other, 99));
        while (!page.path("nextBefore").isNull()) {
            page = user.get(path + "&before=" + page.path("nextBefore").asLong())
                    .json();
            collect(page, amounts);
        }

        assertThat(amounts).containsExactly(-6L, -5L, -4L, -3L, -2L, -1L, 1_000L);
        JsonNode oldest = page.path("items").path(0);
        assertThat(oldest.path("type").asText()).isEqualTo("TOP_UP");
        assertThat(oldest.path("balanceAfterMinor").asLong()).isEqualTo(1_000);
    }

    @Test
    void badInputIsAProblemDocumentThatNamesTheField() {
        ApiClient user = newUser();
        UUID wallet = user.openWallet("INR", 100);

        Response negative = user.pay("/api/v1/transfers", transfer(wallet, UUID.randomUUID(), -5));
        assertThat(negative.status()).isEqualTo(400);
        assertThat(negative.headers().firstValue("Content-Type")).contains("application/problem+json");
        assertThat(negative.json().path("type").asText()).isEqualTo("urn:vaultrail:problem:invalid-request");
        assertThat(negative.json().path("fields").has("amountMinor")).isTrue();

        assertThat(user.pay("/api/v1/transfers", transfer(wallet, UUID.randomUUID(), Long.MAX_VALUE))
                        .status())
                .isEqualTo(400);
        assertThat(user.pay("/api/v1/transfers", "{not json").status()).isEqualTo(400);
        assertThat(user.get("/api/v1/wallets/not-a-uuid").status()).isEqualTo(400);
        assertThat(user.get("/api/v1/wallets/" + wallet + "/entries?limit=1000").status())
                .isEqualTo(400);
        // A fraction of a paisa must be refused, not rounded.
        assertThat(user.pay("/api/v1/wallets/" + wallet + "/top-ups", "{\"amountMinor\": 10.5}")
                        .status())
                .isEqualTo(400);
        assertThat(balance(wallet)).isEqualTo(100);
    }

    private static void collect(JsonNode page, List<Long> amounts) {
        page.path("items")
                .forEach(entry -> amounts.add(entry.path("amountMinor").asLong()));
    }
}
