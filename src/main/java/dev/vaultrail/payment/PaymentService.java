package dev.vaultrail.payment;

import dev.vaultrail.common.ApiException;
import dev.vaultrail.common.ErrorCode;
import dev.vaultrail.common.RetryingTransaction;
import dev.vaultrail.config.VaultrailProperties;
import dev.vaultrail.idempotency.IdempotentExecutor;
import dev.vaultrail.idempotency.Reply;
import dev.vaultrail.ledger.Ledger;
import dev.vaultrail.ledger.Ledger.PaymentLink;
import dev.vaultrail.ledger.TransactionType;
import dev.vaultrail.outbox.Outbox;
import dev.vaultrail.payment.PaymentController.AuthorizeRequest;
import dev.vaultrail.payment.PaymentController.CaptureRequest;
import dev.vaultrail.payment.PaymentController.RefundRequest;
import dev.vaultrail.wallet.Wallet;
import dev.vaultrail.wallet.WalletLoader;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Payments in two steps. The payer authorizes, which reserves money without moving it; the payee
 * then captures, voids or refunds. An authorization nobody captures expires.
 *
 * <p>Lock order everywhere: the payment row first, then the wallets in id order. In optimistic mode
 * the UPDATEs take their locks in the same order, because of hibernate.order_updates.
 */
@Service
class PaymentService {
    private final PaymentRepository payments;
    private final WalletLoader walletLoader;
    private final Ledger ledger;
    private final Outbox outbox;
    private final IdempotentExecutor idempotent;
    private final RetryingTransaction transaction;
    private final VaultrailProperties properties;
    private final Clock clock;

    PaymentService(
            PaymentRepository payments,
            WalletLoader walletLoader,
            Ledger ledger,
            Outbox outbox,
            IdempotentExecutor idempotent,
            RetryingTransaction transaction,
            VaultrailProperties properties,
            Clock clock) {
        this.payments = payments;
        this.walletLoader = walletLoader;
        this.ledger = ledger;
        this.outbox = outbox;
        this.idempotent = idempotent;
        this.transaction = transaction;
        this.properties = properties;
        this.clock = clock;
    }

    Reply authorize(UUID userId, String key, AuthorizeRequest request) {
        if (request.payerWalletId().equals(request.payeeWalletId())) {
            throw new ApiException(ErrorCode.SAME_WALLET, "A payment needs two different wallets.");
        }
        return idempotent.execute(userId, key, "authorize", request, HttpStatus.CREATED, () -> {
            // The payee's wallet is only read, but it is cheaper to load both in one ordered query.
            WalletLoader.Loaded wallets = walletLoader.forUpdate(request.payerWalletId(), request.payeeWalletId());
            Wallet payer = wallets.ownedBy(userId, request.payerWalletId());
            Wallet payee = wallets.recipient(request.payeeWalletId());
            if (!payer.currency().equals(payee.currency())) {
                throw new ApiException(ErrorCode.CURRENCY_MISMATCH, "Both wallets must have the same currency.");
            }
            payer.hold(request.amountMinor());
            Instant now = clock.instant();
            Payment payment = payments.saveAndFlush(new Payment(
                    payer.id(),
                    payee.id(),
                    payer.currency(),
                    request.amountMinor(),
                    now,
                    now.plus(properties.payments().holdTtl())));
            publish("payment.authorized", payment);
            return PaymentView.of(payment);
        });
    }

    Reply capture(UUID userId, String key, UUID paymentId, CaptureRequest request) {
        return idempotent.execute(userId, key, "capture:" + paymentId, request, HttpStatus.OK, () -> {
            PaymentWithWallets loaded = loadAsPayee(userId, paymentId, "capture");
            Payment payment = loaded.payment();
            payment.capture(
                    request.amountMinor() == null ? payment.authorized() : request.amountMinor(), clock.instant());
            loaded.payer().releaseHold(payment.authorized());
            ledger.post(
                    TransactionType.CAPTURE,
                    userId,
                    null,
                    loaded.payer(),
                    loaded.payee(),
                    payment.captured(),
                    new PaymentLink(paymentId, null));
            publish("payment.captured", payment);
            return PaymentView.of(payment);
        });
    }

    Reply cancel(UUID userId, String key, UUID paymentId) {
        return idempotent.execute(userId, key, "void:" + paymentId, Map.of(), HttpStatus.OK, () -> {
            PaymentWithWallets loaded = loadAsPayee(userId, paymentId, "void");
            loaded.payment().cancel();
            loaded.payer().releaseHold(loaded.payment().authorized());
            publish("payment.voided", loaded.payment());
            return PaymentView.of(loaded.payment());
        });
    }

    Reply refund(UUID userId, String key, UUID paymentId, RefundRequest request) {
        return idempotent.execute(userId, key, "refund:" + paymentId, request, HttpStatus.CREATED, () -> {
            PaymentWithWallets loaded = loadAsPayee(userId, paymentId, "refund");
            loaded.payment().refund(request.amountMinor());
            ledger.post(
                    TransactionType.REFUND,
                    userId,
                    null,
                    loaded.payee(),
                    loaded.payer(),
                    request.amountMinor(),
                    new PaymentLink(paymentId, ledger.captureOf(paymentId)));
            publish("payment.refunded", loaded.payment());
            return PaymentView.of(loaded.payment());
        });
    }

    PaymentView get(UUID userId, UUID paymentId) {
        return transaction.run(() -> {
            Payment payment = payments.findById(paymentId).orElseThrow(() -> ApiException.notFound("Payment"));
            if (!walletLoader.ownsAny(userId, payment.payerWalletId(), payment.payeeWalletId())) {
                throw ApiException.notFound("Payment");
            }
            return PaymentView.of(payment);
        });
    }

    /** @return false if someone else has just handled this payment, or is handling it now */
    boolean expire(UUID paymentId) {
        return transaction.run(() -> {
            Optional<Payment> hold = payments.findOpenHoldSkipLocked(paymentId);
            if (hold.isEmpty()) {
                return false;
            }
            Payment payment = hold.get();
            payment.expire(clock.instant());
            walletLoader
                    .forUpdate(payment.payerWalletId())
                    .get(payment.payerWalletId())
                    .releaseHold(payment.authorized());
            publish("payment.expired", payment);
            return true;
        });
    }

    private PaymentWithWallets loadAsPayee(UUID userId, UUID paymentId, String action) {
        PaymentWithWallets loaded = (switch (properties.locking()) {
                    case PESSIMISTIC -> lockWithWallets(paymentId);
                    case OPTIMISTIC -> payments.findWithWallets(paymentId);
                })
                .orElseThrow(() -> ApiException.notFound("Payment"));
        if (!loaded.payee().isOwnedBy(userId)) {
            // The payer may see this payment, so 403 tells them nothing new. For anyone else the
            // payment does not exist.
            throw loaded.payer().isOwnedBy(userId)
                    ? new ApiException(ErrorCode.NOT_ALLOWED, "Only the payee can " + action + " a payment.")
                    : ApiException.notFound("Payment");
        }
        return loaded;
    }

    /** Two statements are fine here: once the payment is locked, nobody else can release its hold. */
    private Optional<PaymentWithWallets> lockWithWallets(UUID paymentId) {
        return payments.findByIdForUpdate(paymentId).map(payment -> {
            WalletLoader.Loaded wallets = walletLoader.forUpdate(payment.payerWalletId(), payment.payeeWalletId());
            return new PaymentWithWallets(
                    payment, wallets.get(payment.payerWalletId()), wallets.get(payment.payeeWalletId()));
        });
    }

    private void publish(String type, Payment payment) {
        outbox.append(
                type,
                payment.id(),
                Map.of(
                        "paymentId", payment.id(),
                        "status", payment.status(),
                        "currency", payment.currency(),
                        "authorizedMinor", payment.authorized(),
                        "capturedMinor", payment.captured(),
                        "refundedMinor", payment.refunded()));
    }
}
