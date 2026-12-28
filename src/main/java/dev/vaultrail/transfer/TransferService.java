package dev.vaultrail.transfer;

import dev.vaultrail.common.ApiException;
import dev.vaultrail.common.ErrorCode;
import dev.vaultrail.idempotency.IdempotentExecutor;
import dev.vaultrail.idempotency.Reply;
import dev.vaultrail.ledger.Ledger;
import dev.vaultrail.ledger.TransactionType;
import dev.vaultrail.transfer.TransferController.TransferRequest;
import dev.vaultrail.transfer.TransferController.TransferResponse;
import dev.vaultrail.wallet.Wallet;
import dev.vaultrail.wallet.WalletLoader;
import dev.vaultrail.wallet.WalletView;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
class TransferService {
    private final IdempotentExecutor idempotent;
    private final WalletLoader loader;
    private final Ledger ledger;

    TransferService(IdempotentExecutor idempotent, WalletLoader loader, Ledger ledger) {
        this.idempotent = idempotent;
        this.loader = loader;
        this.ledger = ledger;
    }

    Reply transfer(UUID userId, String key, TransferRequest request) {
        if (request.fromWalletId().equals(request.toWalletId())) {
            throw new ApiException(ErrorCode.SAME_WALLET, "A transfer needs two different wallets.");
        }
        return idempotent.execute(userId, key, "transfer", request, HttpStatus.CREATED, () -> {
            WalletLoader.Loaded loaded = loader.forUpdate(request.fromWalletId(), request.toWalletId());
            Wallet from = loaded.ownedBy(userId, request.fromWalletId());
            Wallet to = loaded.recipient(request.toWalletId());
            if (!from.currency().equals(to.currency())) {
                throw new ApiException(ErrorCode.CURRENCY_MISMATCH, "Both wallets must have the same currency.");
            }
            UUID transactionId = ledger.post(
                    TransactionType.TRANSFER, userId, request.description(), from, to, request.amountMinor());
            return new TransferResponse(transactionId, to.id(), request.amountMinor(), WalletView.of(from));
        });
    }
}
