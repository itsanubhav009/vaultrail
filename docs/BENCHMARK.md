# Benchmark

Three runs on GitHub's standard Linux machines (4 virtual CPUs), each with its own Postgres 16 and
Redis 7. Raw results are in [`bench/results/`](../bench/results). Each cell shows run 1 / run 2 / run 3.

| Locking | Load on wallets | Transfers per second | Median ms | p95 ms | p99 ms | Gave up (503) |
|---|---|---|---|---|---|---|
| pessimistic | spread over 200 | 401 / 614 / 550 | 67 / 48 / 55 | 159 / 83 / 94 | 289 / 118 / 125 | 0 / 0 / 0 |
| pessimistic | on 4 hot | 201 / 476 / 519 | 75 / 36 / 33 | 552 / 230 / 217 | 1,130 / 393 / 373 | 0 / 0 / 0 |
| optimistic | spread over 200 | 443 / 623 / 795 | 56 / 44 / 36 | 172 / 101 / 71 | 256 / 156 / 102 | 0 / 0 / 0 |
| optimistic | on 4 hot | 176 / 311 / 392 | 35 / 21 / 16 | 699 / 504 / 451 | 999 / 670 / 627 | 696 / 692 / 639 |

All 165,025 measured transfers were followed by a reconciliation of the whole ledger. It was clean after
every part.

## What this shows

- **On hot wallets, pessimistic locking wins in every run**, by 14% to 53%. An optimistic transfer that
  loses the race has done its work for nothing and starts again. After the last attempt 5% to 12% of
  the requests got a `503`. Pessimistic locking refused none.
- **On spread load, optimistic is as fast or faster**, by 1% to 45%.
- That is why pessimistic is the default: a payment service has hot rows, such as a large merchant's
  wallet, and this mode never refused a request.
- **Hot wallets are slow in both modes.** Transfers on one wallet happen one after another. In run 1 the
  slowest 1% took about a second either way.

## What it does not show

- **Not the highest possible speed.** The clients, the service, Postgres and Redis share 4 virtual CPUs.
  A database on its own machine would change every number.
- **Not one speed for all machines.** GitHub gave each run another processor, and run 1 was clearly
  slower than the others. Compare the modes within a run, not the runs with each other.
- **Not latency at a fixed rate.** 32 clients send a transfer, wait for the answer, and send the next
  one. When the service slows down, they send less.

## How it is measured

- Each part has 10 seconds of warm-up, which is not counted, and 30 seconds of measurement.
- Every part gets a new database and a new process. Every transfer has its own idempotency key, so
  nothing is answered from the replay cache.
- A `503` after the last retry is counted separately and not repeated.
- A part whose ledger does not reconcile fails the run.

## Repeat it

On GitHub: `gh workflow run bench.yml` in a fork. On your machine:

```bash
./mvnw package -DskipTests
DB_HOST=127.0.0.1 DB_PORT=5432 DB_USER=vaultrail REDIS_URL=redis://127.0.0.1:6379 bench/run.sh
```

This needs `k6`, `jq`, `psql`, and a Postgres user that may create databases. It drops and creates
`vaultrail_bench`.

A laptop in normal use is a poor place for this. The same part gave 956 and then 1,587 transfers per
second on mine within minutes, so those numbers are not used here.
