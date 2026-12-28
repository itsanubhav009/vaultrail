package dev.vaultrail.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import dev.vaultrail.idempotency.IdempotentExecutor;
import dev.vaultrail.idempotency.Reply;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.UUID;

/** Talks to the running service over real HTTP, as one user or as nobody. */
public final class ApiClient {
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final ObjectMapper JSON = new ObjectMapper();

    public record Response(int status, HttpHeaders headers, String text, JsonNode json) {
        public boolean isReplay() {
            return "true".equals(headers.firstValue(Reply.REPLAYED_HEADER).orElse(null));
        }

        /** The machine-readable error code of a problem document. */
        public String code() {
            return json.path("code").asText();
        }

        public UUID id() {
            return UUID.fromString(json.path("id").asText());
        }
    }

    private final String baseUrl;
    private final String token;

    public ApiClient(String baseUrl, String token) {
        this.baseUrl = baseUrl;
        this.token = token;
    }

    public Response get(String path) {
        return send(request(path).GET());
    }

    public Response post(String path, Object body) {
        return send(request(path).POST(json(body)));
    }

    /** A money operation with a key of its own. */
    public Response pay(String path, Object body) {
        return pay(UUID.randomUUID().toString(), path, body);
    }

    public Response pay(String key, String path, Object body) {
        return send(request(path).header(IdempotentExecutor.KEY_HEADER, key).POST(json(body)));
    }

    /** What a correct client does on 503: wait and send the same request with the same key. */
    public Response payUntilDecided(String path, Object body) {
        String key = UUID.randomUUID().toString();
        while (true) {
            Response response = pay(key, path, body);
            if (response.status() != 503) {
                return response;
            }
            pause(50);
        }
    }

    public UUID openWallet(String currency) {
        return post("/api/v1/wallets", Map.of("currency", currency)).id();
    }

    public UUID openWallet(String currency, long amount) {
        UUID wallet = openWallet(currency);
        Response topUp = payUntilDecided("/api/v1/wallets/" + wallet + "/top-ups", Map.of("amountMinor", amount));
        if (topUp.status() != 201) {
            throw new IllegalStateException(topUp.toString());
        }
        return wallet;
    }

    public static Map<String, Object> transfer(UUID from, UUID to, long amount) {
        return Map.of("fromWalletId", from, "toWalletId", to, "amountMinor", amount);
    }

    public static Map<String, Object> payment(UUID payer, UUID payee, long amount) {
        return Map.of("payerWalletId", payer, "payeeWalletId", payee, "amountMinor", amount);
    }

    private HttpRequest.Builder request(String path) {
        HttpRequest.Builder request =
                HttpRequest.newBuilder(URI.create(baseUrl + path)).header("Content-Type", "application/json");
        return token == null ? request : request.header("Authorization", "Bearer " + token);
    }

    private static HttpRequest.BodyPublisher json(Object body) {
        try {
            return HttpRequest.BodyPublishers.ofString(body instanceof String s ? s : JSON.writeValueAsString(body));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Response send(HttpRequest.Builder request) {
        try {
            HttpResponse<String> response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
            String text = response.body();
            JsonNode json =
                    text.startsWith("{") || text.startsWith("[") ? JSON.readTree(text) : MissingNode.getInstance();
            return new Response(response.statusCode(), response.headers(), text, json);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
