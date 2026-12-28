package dev.vaultrail.wallet;

import dev.vaultrail.common.ApiException;
import dev.vaultrail.config.LockingMode;
import dev.vaultrail.config.VaultrailProperties;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Loads wallets that are about to change, in the way the configured locking mode needs. Load every
 * wallet of an operation in one call: the lock order, and so the absence of deadlocks, depends on it.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class WalletLoader {
    private final WalletRepository wallets;
    private final LockingMode mode;

    WalletLoader(WalletRepository wallets, VaultrailProperties properties) {
        this.wallets = wallets;
        this.mode = properties.locking();
    }

    public Loaded forUpdate(UUID... ids) {
        List<UUID> wanted = List.of(ids);
        return new Loaded(
                switch (mode) {
                    case PESSIMISTIC -> wallets.findAllOrderedForUpdate(wanted);
                    case OPTIMISTIC -> wallets.findAllOrdered(wanted);
                });
    }

    /** The wallet that money comes from when it enters the system. */
    public UUID externalWalletIdFor(UUID walletId) {
        return wallets.findExternalWalletId(walletId).orElseThrow(() -> ApiException.notFound("Wallet"));
    }

    @Transactional(readOnly = true)
    public boolean ownsAny(UUID userId, UUID... walletIds) {
        return wallets.existsByOwnerIdAndIdIn(userId, List.of(walletIds));
    }

    public record Loaded(List<Wallet> wallets) {
        /** 404 and not 403 for someone else's wallet: a 403 would confirm that the id exists. */
        public Wallet ownedBy(UUID userId, UUID walletId) {
            return wallets.stream()
                    .filter(w -> w.id().equals(walletId) && w.isOwnedBy(userId))
                    .findFirst()
                    .orElseThrow(() -> ApiException.notFound("Wallet"));
        }

        /** Any user's wallet, for paying into it. External wallets are not addressable. */
        public Wallet recipient(UUID walletId) {
            return wallets.stream()
                    .filter(w -> w.id().equals(walletId) && w.kind() == WalletKind.USER)
                    .findFirst()
                    .orElseThrow(() -> ApiException.notFound("Recipient wallet"));
        }

        public Wallet get(UUID walletId) {
            return wallets.stream()
                    .filter(w -> w.id().equals(walletId))
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("wallet " + walletId + " was not loaded"));
        }
    }
}
