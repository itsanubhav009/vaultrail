package dev.vaultrail.transfer;

import dev.vaultrail.auth.CurrentUser;
import dev.vaultrail.common.Limits;
import dev.vaultrail.idempotency.IdempotentExecutor;
import dev.vaultrail.wallet.WalletView;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
class TransferController {
    record TransferRequest(
            @NotNull UUID fromWalletId,
            @NotNull UUID toWalletId,
            @NotNull @Positive @Max(Limits.MAX_AMOUNT) Long amountMinor,
            @Size(max = 140) String description) {}

    /** Shows the sender's wallet only. The recipient's balance is not the sender's business. */
    record TransferResponse(UUID transactionId, UUID toWalletId, long amountMinor, WalletView fromWallet) {}

    private final TransferService service;

    TransferController(TransferService service) {
        this.service = service;
    }

    @PostMapping("/api/v1/transfers")
    @ApiResponse(responseCode = "201", content = @Content(schema = @Schema(implementation = TransferResponse.class)))
    ResponseEntity<String> transfer(
            @CurrentUser UUID userId,
            @RequestHeader(IdempotentExecutor.KEY_HEADER) String key,
            @Valid @RequestBody TransferRequest request) {
        return service.transfer(userId, key, request).toResponse();
    }
}
