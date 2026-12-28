package dev.vaultrail.wallet;

import dev.vaultrail.common.ApiException;
import dev.vaultrail.common.ErrorCode;
import dev.vaultrail.idempotency.IdempotentExecutor;
import dev.vaultrail.idempotency.Reply;
import dev.vaultrail.ledger.EntryPage;
import dev.vaultrail.ledger.Ledger;
import dev.vaultrail.ledger.TransactionType;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
class WalletService {
    private final WalletRepository wallets;
    private final WalletLoader loader;
    private final Ledger ledger;
    private final IdempotentExecutor idempotent;
    private final Clock clock;

    WalletService(
            WalletRepository wallets, WalletLoader loader, Ledger ledger, IdempotentExecutor idempotent, Clock clock) {
        this.wallets = wallets;
        this.loader = loader;
        this.ledger = ledger;
        this.idempotent = idempotent;
        this.clock = clock;
    }

    WalletView open(UUID userId, String currency) {
        if (!wallets.existsByKindAndCurrency(WalletKind.EXTERNAL, currency)) {
            throw new ApiException(ErrorCode.UNSUPPORTED_CURRENCY, currency + " is not supported.");
        }
        try {
            return WalletView.of(wallets.saveAndFlush(Wallet.ofUser(userId, currency, clock.instant())));
        } catch (DataIntegrityViolationException e) {
            // Insert and let the constraint decide: checking first would leave a race.
            if (String.valueOf(e.getMessage()).contains("wallets_owner_currency_key")) {
                throw new ApiException(ErrorCode.WALLET_EXISTS, "You already have a wallet in " + currency + ".");
            }
            throw e;
        }
    }

    List<WalletView> list(UUID userId) {
        return wallets.findByOwnerIdOrderByCurrency(userId).stream()
                .map(WalletView::of)
                .toList();
    }

    WalletView get(UUID userId, UUID walletId) {
        return WalletView.of(owned(userId, walletId));
    }

    EntryPage entries(UUID userId, UUID walletId, Long before, int limit) {
        owned(userId, walletId);
        return ledger.entries(walletId, before, limit);
    }

    /** Simulates money arriving from outside. A real system would do this on a bank's callback. */
    Reply topUp(UUID userId, String key, UUID walletId, WalletController.TopUpRequest request) {
        return idempotent.execute(userId, key, "top-up:" + walletId, request, HttpStatus.CREATED, () -> {
            UUID externalId = loader.externalWalletIdFor(walletId);
            WalletLoader.Loaded loaded = loader.forUpdate(walletId, externalId);
            Wallet wallet = loaded.ownedBy(userId, walletId);
            UUID transactionId = ledger.post(
                    TransactionType.TOP_UP, userId, null, loaded.get(externalId), wallet, request.amountMinor());
            return new WalletController.TopUpResponse(transactionId, WalletView.of(wallet));
        });
    }

    private Wallet owned(UUID userId, UUID walletId) {
        return wallets.findById(walletId)
                .filter(w -> w.isOwnedBy(userId))
                .orElseThrow(() -> ApiException.notFound("Wallet"));
    }
}
