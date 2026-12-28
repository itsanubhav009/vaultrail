# Design

## The parts

```
HTTP -> controller -> service -> IdempotentExecutor -> RetryingTransaction -> Postgres
                                   |  ^                                         |
                             replay cache (Redis)                          outbox table
                                                                                |
                                                     OutboxRelay -> Redis Stream vaultrail.events
```

| Package | Responsibility |
|---|---|
| `wallet` | `Wallet` (balance, held, available), loading wallets under the configured lock |
| `ledger` | `Ledger.post`, the only code that changes a balance; reconciliation |
| `transfer`, `payment` | the operations; `Payment` is the state machine |
| `idempotency` | the key table, the Redis copy, and the order in which they are used |
| `outbox` | events stored with the change and published afterwards |
| `common` | the retry loop, error codes, problem documents |

## The ledger

A wallet's `balance_minor` is a cache. The truth is `ledger_entries`: signed amounts, each with the
balance after it. Every movement is a transaction of entries that sum to zero. Money from outside comes
from an `EXTERNAL` wallet, one per currency, whose negative balance is what users hold in total.

The rules live in Postgres (`V2__ledger_guards.sql`), so they also bind a buggy release and a person
with `psql`:

1. A transaction has at least two entries and sums to zero.
2. A wallet's balance equals the `balance_after` of its latest entry, and every entry continues from the
   one before it.
3. Entries and transactions cannot be updated, deleted or truncated. A refund is a new transaction that
   names the capture.

The first two are **deferred** constraint triggers. They run at `COMMIT`, because in the middle of a
transfer the books are necessarily out of balance.

## One transfer, step by step

1. Look for the key in Redis. A copy means the request was already committed: answer from it.
2. Begin a transaction, `READ COMMITTED`.
3. `INSERT` the key with `ON CONFLICT DO NOTHING`. If another transaction holds the same key, Postgres
   makes this statement wait until that one ends.
   - It committed: zero rows are inserted. Read its response and replay it.
   - It rolled back: our insert succeeds, and we do the work.
4. Load both wallets in id order, with or without a lock.
5. Check ownership, currency and available funds. Change both balances and flush.
6. Insert the ledger transaction, its two entries and an outbox event.
7. Store the response next to the key. Commit; the deferred triggers run now.
8. Copy the response to Redis.

The key and the money are in one transaction, so there is no moment at which a crash could leave one
without the other. A separate "claim the key" transaction would need a recovery process for keys that
were claimed and never finished.

Only successful responses are stored. A refused request rolled back and changed nothing, so the same key
may succeed later, for example after a top-up.

## Two locking modes

| | `PESSIMISTIC` (default) | `OPTIMISTIC` |
|---|---|---|
| Read | `SELECT ... FOR NO KEY UPDATE`, ordered by id | plain `SELECT` |
| Conflict | the second request waits | the second request's `UPDATE ... WHERE version = ?` matches no row |
| Then | it reads the new balance and goes on | the whole transaction starts again, after a random pause |
| Limit | `lock_timeout` of 5 s, then 503 | 10 attempts, then 503 |

`FOR NO KEY UPDATE` is what Hibernate sends for `PESSIMISTIC_WRITE` on Postgres. It is weaker than
`FOR UPDATE` in one useful way: it does not block the foreign-key checks of other tables.

**Deadlocks** need two transactions that lock the same rows in opposite order. The order here is always
the payment, then wallets by id. In optimistic mode the `UPDATE`s take the row locks, and
`hibernate.order_updates` sorts them the same way. A deadlock would still be caught (SQLSTATE `40P01`)
and retried.

**The retry loop is outside the transaction** (`RetryingTransaction`). A transaction that lost has read
stale data and cannot be repaired from within. `open-in-view` is off for the same reason: a session
that outlives the attempt would return the stale entity again.

### Three bugs the tests found

- **A lost race became a 500.** `Ledger` calls `EntityManager.flush()` directly. Spring translates JPA
  exceptions only when they pass through a repository, so the loop saw
  `jakarta.persistence.OptimisticLockException` and did not recognise it.
- **Read skew.** In optimistic mode, a capture first read the payment and then the wallets. Under
  `READ COMMITTED` each statement has its own snapshot, and another capture could commit in between: the
  payment looked authorized while the wallet no longer held anything. The version check would have
  protected the money, but the request failed with a 500 instead of a retry. Now one statement reads all
  three rows (`PaymentRepository.findWithWallets`).
- **`"amountMinor": 10.5` was accepted as 10.** That is Jackson's default. It is switched off.

### What is left without the locks

An experiment, repeated by hand and not part of the suite: remove `@Version` from `Wallet` and `@Lock`
from `WalletRepository`, then run `PessimisticConcurrencyIT`. Four of its eight tests fail. The balance
triggers still abort every transaction built on a stale balance. With the two wallet triggers dropped as
well, all 250 transfers report success on money for 100.

The same experiment shows what the triggers do **not** cover: `held_minor`. It is protected by the locks
and a CHECK constraint, and verified by reconciliation.

## Payments

```
AUTHORIZED -> CAPTURED -> PARTIALLY_REFUNDED -> REFUNDED
           -> VOIDED
           -> EXPIRED
```

Authorizing moves nothing. It raises `held_minor`, so the money can no longer be spent, and no ledger
entry is written because no money has moved. A capture releases the whole hold and moves the captured
part; there is one capture per payment, which a partial unique index also enforces.

The deadline counts, not the expiry job: a capture after `expires_at` is refused even if the job has not
run. The job lists expired holds without locks, then handles each in its own transaction behind
`FOR UPDATE SKIP LOCKED`. Several instances can run it, and one payment that fails does not stop the rest.

## Redis

Redis has two jobs and neither is the truth.

- **Replay cache.** Written after the commit and never before, so it cannot describe a transaction that
  rolled back. A miss and an error are treated alike: ask Postgres. After an error the cache is left
  alone for a second, so a frozen Redis costs one timeout and not one per request.
- **Event stream.** The relay reads the outbox with `SKIP LOCKED`, sends `XADD`, and marks the rows. A
  crash in between sends them again: delivery is **at least once**. Consumers must ignore an `eventId`
  they have seen. Order is only approximate when several relays run.

Readiness does not include Redis. If it did, losing a cache would take every instance out of rotation.

## Security

- Tokens are HS256 JWTs, valid for 15 minutes. The algorithm and the issuer are fixed in the decoder.
- There is no default secret. Without at least 32 bytes in `JWT_SECRET` the service does not start.
- The user id comes from the token and never from the request.
- Someone else's wallet is a 404: a 403 would confirm that the id exists. The payer of a payment gets a
  403 when trying to capture it, because the payer may already see that payment.
- Registration cannot create an admin. The admin account comes from the server's configuration.
- An unknown email costs a BCrypt check too, so response time does not reveal who is registered.
- Metrics are on a separate port that Compose binds to localhost only.

## Watching it

| Metric | Meaning |
|---|---|
| `vaultrail_tx_conflicts_total{reason,retried}` | lost races, deadlocks and lock timeouts |
| `vaultrail_idempotent_requests_total{outcome}` | executed, `replayed_redis`, `replayed_postgres` |
| `vaultrail_replay_cache_errors_total` | failed Redis calls |
| `vaultrail_outbox_published_total` | events sent |
| `vaultrail_reconciliation_mismatched_wallets` | must be 0; `NaN` until the first run |
| `vaultrail_reconciliation_imbalance_minor` | must be 0; `NaN` until the first run |
