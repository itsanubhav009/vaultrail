package dev.vaultrail.payment;

import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

interface PaymentRepository extends JpaRepository<Payment, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Payment p where p.id = :id")
    Optional<Payment> findByIdForUpdate(UUID id);

    /**
     * For optimistic mode. It has to be one statement: under READ COMMITTED every statement sees its
     * own snapshot, so with two of them a capture could commit in between, and we would see a payment
     * that is still authorized next to a wallet that no longer holds anything.
     */
    @Query(
            """
            select new dev.vaultrail.payment.PaymentWithWallets(p, payer, payee)
              from Payment p, Wallet payer, Wallet payee
             where p.id = :id and payer.id = p.payerWalletId and payee.id = p.payeeWalletId""")
    Optional<PaymentWithWallets> findWithWallets(UUID id);

    @Query(
            """
            select p.id from Payment p
             where p.status = dev.vaultrail.payment.PaymentStatus.AUTHORIZED and p.expiresAt <= :now
             order by p.expiresAt""")
    List<UUID> findExpiredHolds(Instant now, Limit limit);

    /** Empty when the payment has changed since, or when a capture or another instance has it locked. */
    @Query(
            value = "SELECT * FROM payments WHERE id = :id AND status = 'AUTHORIZED' FOR UPDATE SKIP LOCKED",
            nativeQuery = true)
    Optional<Payment> findOpenHoldSkipLocked(UUID id);
}
