# 15 hard questions about Vaultrail

Questions 11 to 15 are about limitations.

---

**1. Two requests spend the same money at the same moment. What happens?**

In `PESSIMISTIC` mode both run `SELECT ... FOR NO KEY UPDATE` on the wallet (`WalletRepository`). One
gets the row. The other waits until the first commits, then reads the new balance and is refused if the
money is gone. In `OPTIMISTIC` mode both read version 7, both try
`UPDATE ... WHERE id = ? AND version = 7`, and the second one matches no row. Its transaction rolls back
and starts again (`RetryingTransaction`). Behind both there is a CHECK constraint,
`balance_minor - held_minor >= 0`. The test sends 250 parallel transfers against money for 100 and
expects exactly 100 successes.

**2. How do you know the test would notice missing locks?**

`LostUpdateControlIT` runs a naive read-then-write on a scratch table. A barrier makes ten transactions
read before any of them writes, so the result is not luck: 1000 becomes 999 instead of 990. I also
removed the locks from the real code. Four of the eight concurrency tests failed (docs/DESIGN.md, "What
is left without the locks").

**3. Pessimistic or optimistic: which one would you choose?**

It depends on how often two requests want the same row. If rarely, optimistic never waits and holds no
lock while it thinks. If often, optimistic throws away finished work: every loser repeats its
transaction, while in pessimistic mode it only waits. Money services have hot rows, such as a large
merchant's wallet, so pessimistic is the default. I measured both three times: on
4 hot wallets pessimistic committed 14% to 53% more transfers and refused none, while optimistic refused
5% to 12% after its retries. Spread over 200 wallets, optimistic was 1% to 45% faster
([BENCHMARK.md](BENCHMARK.md)).

**4. Why is the retry loop outside the transaction?**

After a lost race the transaction is useless. What it read is stale, and the persistence context still
holds the old entity. Every attempt needs a new transaction and a new context. With `@Transactional` on
the method that contains the loop, all attempts would share one transaction that is already marked for
rollback. So I use `TransactionTemplate`, where the boundary is visible in the code.

**5. Fifty copies of one request arrive together. Walk me through it.**

Each inserts the key with `ON CONFLICT DO NOTHING`, in the transaction that will move the money
(`IdempotencyStore.claim`). The first insert wins. The other 49 wait inside Postgres, because the
conflicting row is not committed yet. When it commits, their insert returns zero rows. They read the
stored response and answer with it and `Idempotent-Replayed: true`. If the first one rolls back, one of
the waiting ones inserts the key and does the work.

**6. Why not `SETNX` in Redis for idempotency?**

Because Redis and Postgres cannot commit together. If the service crashes between them, either the key
exists and the money never moved, or the money moved and the key is missing. Then the retry pays twice.
Here the key and the money are in one Postgres transaction. Redis only gets a copy after the commit.
`RedisOutageIT` stops and freezes Redis and shows that duplicates are still caught.

**7. How do you prevent deadlocks between A→B and B→A?**

By always locking in one order: the payment first, then wallets by id, whatever the direction of the
transfer. `ORDER BY id` in the locking query is enough, because Postgres locks rows in the order it
returns them. In optimistic mode the `UPDATE`s take the locks, and `hibernate.order_updates` sorts them.
The test runs 200 opposite transfers and checks that the deadlock counter did not move.

**8. You check funds in Java. Why have triggers as well?**

Java gives a clear error message. The trigger gives the guarantee, also for a script, a future service or
a bug. The balance trigger is deferred to `COMMIT`, because a transfer inserts two entries and is out of
balance after the first. `LedgerGuardsIT` attacks the ledger with plain SQL. It also contains one correct
SQL transfer that is accepted, so the refusals are not caused by the way the test writes.

**9. Which bug taught you the most?**

Read skew in optimistic mode. A capture read the payment in one statement and the wallets in the next.
Under `READ COMMITTED` every statement has its own snapshot, so another capture could commit between
them. The payment still looked authorized, but its hold was already released, and the request failed with
a 500. The version check would have protected the money, but it only runs at the end. I first made the
test repeat the race over many rounds so that it failed often, and then loaded all three rows in one
statement (`PaymentRepository.findWithWallets`). `REPEATABLE READ` would also have worked, but then
Postgres reports conflicts itself, and `@Version` would have had nothing left to do.

**10. Why an outbox? Why not publish to Redis after the commit?**

The process can die between the commit and the publish, and the event is lost. With the outbox the event
is a row in the same transaction. `OutboxRelay` publishes it later and marks it. A crash between those
two steps publishes it twice, so this is at-least-once delivery, and consumers must ignore an `eventId`
they have seen. `OutboxIT.aCrashBeforeTheCommitPublishesTheSameEventAgain` shows the duplicate.

---

**11. Limitation: what is your bottleneck?**

One row per currency: the `EXTERNAL` wallet. Every top-up in rupees changes it, so rupee top-ups run one
after another. The same is true of any single popular wallet. The usual fix is to split a hot wallet into
several rows and add them up when reading. For the external wallet that is easy, because nobody checks
its available funds. For a merchant's wallet it makes the funds check harder. I have not built it.

**12. Limitation: can duplicates exhaust your connection pool?**

Yes. A duplicate that waits for the first request holds a database connection while it waits. Twenty
copies of a slow request could occupy the whole pool of 20 for up to `lock_timeout`, 5 seconds, and then
get a 503. No money is at risk, but other users would wait. A short-lived "in progress" marker in Redis
could refuse most duplicates before they need a connection. Postgres would still decide.

**13. Limitation: what do the triggers not protect?**

`held_minor`. The balance has a trigger that compares it with the ledger, but holds are not ledger
entries. They depend on the locks and a CHECK constraint, and reconciliation compares them with the open
authorizations. Also, the service connects as the owner of the tables, and an owner can drop a trigger. In
production, migrations and the service should use two database roles.

**14. Limitation: what is missing in the security?**

Tokens cannot be revoked. A stolen one works until it expires, at most 15 minutes, and there are no
refresh tokens. HS256 means that whoever can verify a token can also create one. That is acceptable for
one service. For several I would use RS256 and an identity provider. Login has no rate limit. And top-ups
are simulated: a user credits their own wallet, where a real system would wait for a signed callback from
a bank or payment provider.

**15. Limitation: what happens when the data grows?**

Reconciliation adds up the whole ledger on every run, so it becomes slower as the ledger grows. I would
store a checked sum per wallet at the end of each day and add only the newer entries. Idempotency keys
are deleted after 7 days, so a retry older than that would be a new payment. Finally, everything was
tested on one machine with one Postgres. I have not tested failover. With asynchronous replication, a
failover could lose the last committed transfers together with their keys.
