package dev.vaultrail.payment;

import dev.vaultrail.auth.CurrentUser;
import dev.vaultrail.common.Limits;
import dev.vaultrail.idempotency.IdempotentExecutor;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/payments")
class PaymentController {
    record AuthorizeRequest(
            @NotNull UUID payerWalletId,
            @NotNull UUID payeeWalletId,
            @NotNull @Positive @Max(Limits.MAX_AMOUNT) Long amountMinor) {}

    /** Without an amount, the whole authorized amount is captured. */
    record CaptureRequest(@Positive @Max(Limits.MAX_AMOUNT) Long amountMinor) {}

    record RefundRequest(@NotNull @Positive @Max(Limits.MAX_AMOUNT) Long amountMinor) {}

    private final PaymentService service;

    PaymentController(PaymentService service) {
        this.service = service;
    }

    @PostMapping
    @ApiResponse(responseCode = "201", content = @Content(schema = @Schema(implementation = PaymentView.class)))
    ResponseEntity<String> authorize(
            @CurrentUser UUID userId,
            @RequestHeader(IdempotentExecutor.KEY_HEADER) String key,
            @Valid @RequestBody AuthorizeRequest request) {
        return service.authorize(userId, key, request).toResponse();
    }

    @GetMapping("/{id}")
    PaymentView get(@CurrentUser UUID userId, @PathVariable UUID id) {
        return service.get(userId, id);
    }

    @PostMapping("/{id}/capture")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = PaymentView.class)))
    ResponseEntity<String> capture(
            @CurrentUser UUID userId,
            @RequestHeader(IdempotentExecutor.KEY_HEADER) String key,
            @PathVariable UUID id,
            @Valid @RequestBody(required = false) CaptureRequest request) {
        return service.capture(userId, key, id, request == null ? new CaptureRequest(null) : request)
                .toResponse();
    }

    @PostMapping("/{id}/void")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = PaymentView.class)))
    ResponseEntity<String> cancel(
            @CurrentUser UUID userId, @RequestHeader(IdempotentExecutor.KEY_HEADER) String key, @PathVariable UUID id) {
        return service.cancel(userId, key, id).toResponse();
    }

    @PostMapping("/{id}/refunds")
    @ApiResponse(responseCode = "201", content = @Content(schema = @Schema(implementation = PaymentView.class)))
    ResponseEntity<String> refund(
            @CurrentUser UUID userId,
            @RequestHeader(IdempotentExecutor.KEY_HEADER) String key,
            @PathVariable UUID id,
            @Valid @RequestBody RefundRequest request) {
        return service.refund(userId, key, id, request).toResponse();
    }
}
