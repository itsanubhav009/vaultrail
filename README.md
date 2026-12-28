# Vaultrail

An **idempotent payment and wallet ledger service** in Java 21, Spring Boot 3.5, PostgreSQL and Redis.
Users hold wallets, transfer money, and pay in two steps: authorize a hold, then capture, void or
refund it. A request sent twice moves money once, parallel requests cannot spend the same money, and
PostgreSQL itself rejects a ledger that does not add up.

The same service runs with **pessimistic or optimistic locking**, chosen by one property, and every
concurrency test runs in both modes.

## Guarantees

| Guarantee | How | Test that proves it |
|---|---|---|
| Parallel transfers never overspend | `SELECT ... FOR UPDATE`, or `@Version` with retry | 250 parallel transfers on money for 100: exactly 100 succeed (`ConcurrencyContract.onlyTheTransfersTheWalletCanFundSucceed`) |
| A→B and B→A in parallel do not deadlock | rows are always locked in id order | 200 opposite transfers, no deadlock reported (`oppositeTransfersDoNotDeadlock`) |
| A repeated request moves money once | the key is inserted in the transaction that moves the money | 50 simultaneous copies: one transaction, 49 replays (`simultaneousCopiesOfOneRequestMoveMoneyOnce`) |
| The same key with another body is refused | request hash, 422 | `IdempotencyIT.theSameKeyWithAnotherBodyIsRefusedByRedisAndByPostgres` |
| A payment is captured once, and never refunded beyond the capture | state machine, locks, CHECK constraints | `aPaymentIsCapturedOnce`, `refundsNeverExceedTheCapture` |
| Capture, void and expiry have one winner | the payment row is locked first | `captureVoidAndExpiryRaceHasOneWinner` |
| Every ledger transaction sums to zero | deferred constraint trigger | raw SQL is rejected (`LedgerGuardsIT.entriesThatDoNotSumToZeroAreRejected`) |
| A balance cannot change without a ledger entry | deferred constraint trigger | `LedgerGuardsIT.aBalanceCannotChangeWithoutAnEntry` |
| The ledger is append-only | triggers on UPDATE, DELETE and TRUNCATE | `LedgerGuardsIT.historyCannotBeEdited` |
| All of this holds without Redis | Redis is a cache and an event target, never the truth | Redis is stopped and frozen mid-run (`RedisOutageIT`) |
| Events are published at least once | transactional outbox | `OutboxIT.aCrashBeforeTheCommitPublishesTheSameEventAgain` |
| Another user's wallet looks like it does not exist | ownership checks, 404 | `SecurityIT.anotherUsersWalletDoesNotExistForMe` |

`LostUpdateControlIT` is the control experiment: ten withdrawals without locking, on the same database,
lose nine updates.

## Which locking mode is faster?

It depends on whether requests want the same wallets. Transfers per second in three runs on GitHub's
4-CPU machines, where the load generator, the service and both databases share those CPUs:

| | Spread over 200 wallets | On 4 hot wallets |
|---|---|---|
| Pessimistic | 401 / 614 / 550 | **201 / 476 / 519**, none refused |
| Optimistic | **443 / 623 / 795** | 176 / 311 / 392, 5–12% refused after retries |

The whole ledger was reconciled after each part, and was clean every time. Latencies, method and limits
are in [docs/BENCHMARK.md](docs/BENCHMARK.md).

## Run it

With Docker:

```bash
cat > .env <<EOF
JWT_SECRET=$(openssl rand -hex 32)
POSTGRES_PASSWORD=$(openssl rand -hex 16)
ADMIN_EMAIL=admin@example.test
ADMIN_PASSWORD=$(openssl rand -hex 16)
EOF
docker compose up --build --wait
set -a; . ./.env; set +a; ./scripts/smoke.sh     # needs curl and jq
```

The API is on `http://127.0.0.1:8080`, its documentation on `/swagger-ui.html`, and health and
Prometheus metrics on `http://127.0.0.1:9091/actuator`.

Without Docker, against your own servers:

```bash
./mvnw package -DskipTests
JWT_SECRET=$(openssl rand -hex 32) \
DATABASE_URL=jdbc:postgresql://localhost:5432/vaultrail DATABASE_USER=vaultrail DATABASE_PASSWORD=... \
REDIS_URL=redis://localhost:6379 LOCKING_MODE=OPTIMISTIC java -jar target/vaultrail.jar
```

## Test it

```bash
./mvnw test      # 23 unit tests, no infrastructure
./mvnw verify    # plus 73 integration tests, coverage gate and format check
```

`verify` starts PostgreSQL 16 and Redis 7 with Testcontainers. Without Docker, point it at existing
servers. The database is wiped, so its name must end in `_test`:

```bash
VAULTRAIL_TEST_JDBC_URL=jdbc:postgresql://localhost:5432/vaultrail_test \
VAULTRAIL_TEST_REDIS_URL=redis://localhost:6379 ./mvnw verify
```

The build fails below 95% line or 87% branch coverage.

## API

All amounts are whole numbers of minor units (paise, cents). Every `POST` marked with a key needs an
`Idempotency-Key` header. Errors are [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457) problem
documents with a stable `code`.

| Method and path | Key | Who | What |
|---|---|---|---|
| `POST /api/v1/auth/register` | | anyone | create an account |
| `POST /api/v1/auth/login` | | anyone | get a token, valid for 15 minutes |
| `POST /api/v1/wallets` | | user | open a wallet in INR, USD or EUR |
| `GET /api/v1/wallets`, `GET /api/v1/wallets/{id}` | | owner | balance, held and available |
| `GET /api/v1/wallets/{id}/entries?before=&limit=` | | owner | ledger entries, newest first |
| `POST /api/v1/wallets/{id}/top-ups` | yes | owner | simulated money from outside |
| `POST /api/v1/transfers` | yes | sender | move money at once |
| `POST /api/v1/payments` | yes | payer | authorize: reserve money for a payee |
| `GET /api/v1/payments/{id}` | | payer, payee | status and amounts |
| `POST /api/v1/payments/{id}/capture` | yes | payee | take all or part of the hold |
| `POST /api/v1/payments/{id}/void` | yes | payee | give the hold back |
| `POST /api/v1/payments/{id}/refunds` | yes | payee | return part or all of the capture |
| `GET /api/v1/admin/reconciliation` | | admin | compare every balance with the ledger |

A `503` with `Retry-After` means contention: nothing was changed, and the same request with the same
key can be sent again.

## Read next

[docs/DESIGN.md](docs/DESIGN.md) explains the decisions, [docs/INTERVIEW.md](docs/INTERVIEW.md) the
hard questions and the limitations, and [docs/BENCHMARK.md](docs/BENCHMARK.md) the load test.
