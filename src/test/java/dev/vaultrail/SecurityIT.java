package dev.vaultrail;

import static dev.vaultrail.support.ApiClient.payment;
import static dev.vaultrail.support.ApiClient.transfer;
import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import dev.vaultrail.support.ApiClient;
import dev.vaultrail.support.ApiClient.Response;
import dev.vaultrail.support.IntegrationTest;
import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class SecurityIT extends IntegrationTest {
    private static final String RECONCILIATION = "/api/v1/admin/reconciliation";

    @Test
    void everythingButAuthNeedsAToken() {
        Response response = anonymous().get("/api/v1/wallets");

        assertThat(response.status()).isEqualTo(401);
        assertThat(response.code()).isEqualTo("UNAUTHENTICATED");
        assertThat(response.headers().firstValue("Content-Type")).contains("application/problem+json");
        assertThat(anonymous().get(RECONCILIATION).status()).isEqualTo(401);
        assertThat(anonymous().pay("/api/v1/transfers", Map.of()).status()).isEqualTo(401);
    }

    @Test
    void onlyOurOwnUnexpiredTokensAreAccepted() throws Exception {
        Instant later = Instant.now().plusSeconds(600);
        // The first one is valid, so the others are refused for the one thing they change.
        assertThat(callWith(signed(JWT_SECRET, "vaultrail", later))).isEqualTo(200);

        assertThat(callWith(signed("another-secret-0123456789abcdef-xyz", "vaultrail", later)))
                .isEqualTo(401);
        assertThat(callWith(signed(JWT_SECRET, "someone-else", later))).isEqualTo(401);
        assertThat(callWith(signed(JWT_SECRET, "vaultrail", Instant.now().minusSeconds(120))))
                .isEqualTo(401);
        assertThat(callWith(new PlainJWT(claims("vaultrail", later)).serialize()))
                .isEqualTo(401);
        assertThat(callWith("garbage")).isEqualTo(401);
    }

    @Test
    void anotherUsersWalletDoesNotExistForMe() {
        ApiClient victim = newUser();
        UUID theirs = victim.openWallet("INR", 1_000);
        ApiClient attacker = newUser();
        UUID mine = attacker.openWallet("INR");

        Response read = attacker.get("/api/v1/wallets/" + theirs);
        Response unknown = attacker.get("/api/v1/wallets/" + UUID.randomUUID());
        assertThat(read.status()).isEqualTo(404);
        assertThat(read.json().path("detail")).isEqualTo(unknown.json().path("detail"));

        assertThat(attacker.get("/api/v1/wallets/" + theirs + "/entries").status())
                .isEqualTo(404);
        assertThat(attacker.pay("/api/v1/wallets/" + theirs + "/top-ups", Map.of("amountMinor", 1))
                        .status())
                .isEqualTo(404);
        assertThat(attacker.pay("/api/v1/transfers", transfer(theirs, mine, 1_000))
                        .status())
                .isEqualTo(404);
        assertThat(attacker.pay("/api/v1/payments", payment(theirs, mine, 1_000))
                        .status())
                .isEqualTo(404);
        assertThat(attacker.get("/api/v1/wallets").json()).hasSize(1);
        assertThat(balance(theirs)).isEqualTo(1_000);
        assertThat(held(theirs)).isZero();
    }

    @Test
    void theExternalWalletCannotBeUsedThroughTheApi() {
        UUID external = sql.sql("SELECT id FROM wallets WHERE kind = 'EXTERNAL' AND currency = 'INR'")
                .query(UUID.class)
                .single();
        ApiClient user = newUser();
        UUID mine = user.openWallet("INR", 100);

        assertThat(user.pay("/api/v1/transfers", transfer(external, mine, 1)).status())
                .isEqualTo(404);
        assertThat(user.pay("/api/v1/transfers", transfer(mine, external, 1)).status())
                .isEqualTo(404);
        assertThat(user.pay("/api/v1/wallets/" + external + "/top-ups", Map.of("amountMinor", 1))
                        .status())
                .isEqualTo(404);
        assertThat(user.get("/api/v1/wallets/" + external).status()).isEqualTo(404);
    }

    @Test
    void aTransferDoesNotRevealTheRecipientsBalance() {
        UUID recipient = newUser().openWallet("INR", 987_654);
        ApiClient sender = newUser();
        UUID mine = sender.openWallet("INR", 100);

        Response response = sender.pay("/api/v1/transfers", transfer(mine, recipient, 1));

        assertThat(response.status()).isEqualTo(201);
        assertThat(response.text()).doesNotContain("987654").doesNotContain("987655");
        assertThat(response.json().path("fromWallet").path("balanceMinor").asLong())
                .isEqualTo(99);
    }

    @Test
    void reconciliationIsForAdmins() {
        Response asUser = newUser().get(RECONCILIATION);
        assertThat(asUser.status()).isEqualTo(403);
        assertThat(asUser.code()).isEqualTo("FORBIDDEN");

        Response asAdmin = login(ADMIN_EMAIL).get(RECONCILIATION);
        assertThat(asAdmin.status()).isEqualTo(200);
        assertThat(asAdmin.json().path("clean").asBoolean()).isTrue();
    }

    @Test
    void registrationRules() {
        String email = UUID.randomUUID() + "@example.test";
        assertThat(register(email, PASSWORD).status()).isEqualTo(201);

        assertThat(register(email.toUpperCase(), PASSWORD).code()).isEqualTo("EMAIL_TAKEN");
        assertThat(register("not-an-email", PASSWORD).status()).isEqualTo(400);
        assertThat(register("a" + email, "short").status()).isEqualTo(400);
        // 60 characters, but 180 bytes, which BCrypt would cut off.
        assertThat(register("b" + email, "\u20b9".repeat(60)).code()).isEqualTo("INVALID_PASSWORD");
        // The role in the body is ignored.
        anonymous().post("/api/v1/auth/register", Map.of("email", "c" + email, "password", PASSWORD, "role", "ADMIN"));
        assertThat(login("c" + email).get(RECONCILIATION).status()).isEqualTo(403);
    }

    @Test
    void aFailedLoginDoesNotSayWhatWasWrong() {
        Response wrongPassword = login(ADMIN_EMAIL, "not the password");
        Response unknownUser = login("nobody@example.test", "not the password");

        assertThat(wrongPassword.status()).isEqualTo(401);
        assertThat(unknownUser.status()).isEqualTo(401);
        assertThat(wrongPassword.text()).isEqualTo(unknownUser.text());
    }

    @Test
    void passwordsAreStoredAsBcryptHashes() {
        assertThat(sql.sql("SELECT password_hash FROM users WHERE email = ?")
                        .param(ADMIN_EMAIL)
                        .query(String.class)
                        .single())
                .startsWith("$2a$10$");
    }

    @Test
    void metricsAreOnTheManagementPortOnly() {
        assertThat(anonymous().get("/actuator/prometheus").status()).isEqualTo(401);
        Response metrics = management().get("/actuator/prometheus");
        assertThat(metrics.status()).isEqualTo(200);
        assertThat(metrics.text()).contains("vaultrail_reconciliation_mismatched_wallets");
        assertThat(management().get("/actuator/env").status()).isIn(401, 404);
    }

    @Test
    void theApiDescribesItself() {
        Response docs = anonymous().get("/v3/api-docs");

        assertThat(docs.status()).isEqualTo(200);
        assertThat(docs.json().path("paths").has("/api/v1/payments/{id}/refunds"))
                .isTrue();
    }

    private int callWith(String token) {
        return withToken(token).get("/api/v1/wallets").status();
    }

    private Response register(String email, String password) {
        return anonymous().post("/api/v1/auth/register", Map.of("email", email, "password", password));
    }

    private Response login(String email, String password) {
        return anonymous().post("/api/v1/auth/login", Map.of("email", email, "password", password));
    }

    private static JWTClaimsSet claims(String issuer, Instant expiresAt) {
        return new JWTClaimsSet.Builder()
                .issuer(issuer)
                .subject(UUID.randomUUID().toString())
                .claim("role", "USER")
                .expirationTime(Date.from(expiresAt))
                .build();
    }

    private static String signed(String secret, String issuer, Instant expiresAt) throws Exception {
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims(issuer, expiresAt));
        jwt.sign(new MACSigner(secret));
        return jwt.serialize();
    }
}
