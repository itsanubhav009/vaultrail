package dev.vaultrail.wallet;

import dev.vaultrail.auth.CurrentUser;
import dev.vaultrail.common.Limits;
import dev.vaultrail.idempotency.IdempotentExecutor;
import dev.vaultrail.ledger.EntryPage;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/wallets")
class WalletController {
    record OpenWalletRequest(
            @NotNull @Pattern(regexp = "[A-Z]{3}", message = "must be a three-letter ISO 4217 code") String currency) {}

    record TopUpRequest(@NotNull @Positive @Max(Limits.MAX_AMOUNT) Long amountMinor) {}

    record TopUpResponse(UUID transactionId, WalletView wallet) {}

    private final WalletService service;

    WalletController(WalletService service) {
        this.service = service;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    WalletView open(@CurrentUser UUID userId, @Valid @RequestBody OpenWalletRequest request) {
        return service.open(userId, request.currency());
    }

    @GetMapping
    List<WalletView> list(@CurrentUser UUID userId) {
        return service.list(userId);
    }

    @GetMapping("/{id}")
    WalletView get(@CurrentUser UUID userId, @PathVariable UUID id) {
        return service.get(userId, id);
    }

    /** Newest first. Pass the previous page's nextBefore to get the page after it. */
    @GetMapping("/{id}/entries")
    EntryPage entries(
            @CurrentUser UUID userId,
            @PathVariable UUID id,
            @RequestParam(required = false) Long before,
            @RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit) {
        return service.entries(userId, id, before, limit);
    }

    @PostMapping("/{id}/top-ups")
    @ApiResponse(responseCode = "201", content = @Content(schema = @Schema(implementation = TopUpResponse.class)))
    ResponseEntity<String> topUp(
            @CurrentUser UUID userId,
            @RequestHeader(IdempotentExecutor.KEY_HEADER) String key,
            @PathVariable UUID id,
            @Valid @RequestBody TopUpRequest request) {
        return service.topUp(userId, key, id, request).toResponse();
    }
}
