package dev.vaultrail.wallet;

import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

interface WalletRepository extends JpaRepository<Wallet, UUID> {

    @Query("select w from Wallet w where w.id in :ids order by w.id")
    List<Wallet> findAllOrdered(Collection<UUID> ids);

    /** Postgres locks the rows in the order it returns them, so ORDER BY fixes the lock order. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select w from Wallet w where w.id in :ids order by w.id")
    List<Wallet> findAllOrderedForUpdate(Collection<UUID> ids);

    /**
     * Returns only an id on purpose. Loading the wallet here would put an unlocked copy in the
     * persistence context, and the locking query would not refresh it with the row it locked.
     */
    @Query(
            """
            select e.id from Wallet e, Wallet w
             where w.id = :walletId and e.currency = w.currency
               and e.kind = dev.vaultrail.wallet.WalletKind.EXTERNAL""")
    Optional<UUID> findExternalWalletId(UUID walletId);

    /** A currency is supported when it has an EXTERNAL wallet. */
    boolean existsByKindAndCurrency(WalletKind kind, String currency);

    boolean existsByOwnerIdAndIdIn(UUID ownerId, Collection<UUID> ids);

    List<Wallet> findByOwnerIdOrderByCurrency(UUID ownerId);
}
