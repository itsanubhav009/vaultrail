# Benchmark

No results are recorded here yet. This page describes what is measured and how to repeat it.

`bench/run.sh` measures `POST /api/v1/transfers` in four parts: each locking mode, with the load spread
over 200 wallets and concentrated on 4.

- 32 clients send a transfer, wait for the answer, and send the next one. This is a closed loop: when the
  service slows down, the clients send less. The numbers therefore show throughput at a fixed number of
  clients, and not latency at a fixed request rate.
- Each part has 10 seconds of warm-up, which is not counted, and 20 seconds of measurement.
- Every part gets a new database and a new process. Every transfer has its own idempotency key, so
  nothing is answered from the replay cache.
- A `503` after the last retry is counted separately and not repeated.
- At the end of each part the ledger is reconciled. A part that is not clean fails the run.

```bash
./mvnw package -DskipTests
DB_HOST=127.0.0.1 DB_PORT=5432 DB_USER=vaultrail REDIS_URL=redis://127.0.0.1:6379 bench/run.sh
```

It needs `k6`, `jq`, `psql`, and a Postgres user that may create databases. It drops and creates
`vaultrail_bench`. The raw output goes to `bench/results/`.

The clients, the service, Postgres and Redis share one machine, so they compete for the same processor.
