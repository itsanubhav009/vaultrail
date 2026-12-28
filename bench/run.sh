#!/usr/bin/env bash
# Measures transfers in both locking modes, with load spread over many wallets and on a few hot ones.
# Every part gets a new database and a new process, so no part inherits another's rows or JIT state.
#
# Needs k6, jq, psql and a running Postgres and Redis. BENCH_DB is DROPPED and created again.
#   DB_HOST=127.0.0.1 DB_PORT=5432 DB_USER=vaultrail REDIS_URL=redis://127.0.0.1:6379/1 bench/run.sh
# Results: one JSON file per part and summary.json in RESULTS_DIR (default bench/results).
set -euo pipefail
cd "$(dirname "$0")/.."

export DB_HOST="${DB_HOST:-127.0.0.1}" DB_PORT="${DB_PORT:-5432}" DB_USER="${DB_USER:-vaultrail}"
export PGPASSWORD="${DB_PASSWORD:-}"
BENCH_DB="${BENCH_DB:-vaultrail_bench}"
REDIS_URL="${REDIS_URL:-redis://127.0.0.1:6379}"
PORT="${PORT:-18080}"
MANAGEMENT_PORT="${MANAGEMENT_PORT:-18091}"
export CLIENTS="${CLIENTS:-32}" SECONDS_PER_PART="${SECONDS_PER_PART:-20}" WARMUP_SECONDS="${WARMUP_SECONDS:-10}"
SPREAD_WALLETS="${SPREAD_WALLETS:-200}"
HOT_WALLETS="${HOT_WALLETS:-4}"
RESULTS_DIR="${RESULTS_DIR:-bench/results}"
java="${JAVA_HOME:+$JAVA_HOME/bin/}java"

[[ "$BENCH_DB" == *_bench ]] || { echo "BENCH_DB must end in _bench, because it is dropped" >&2; exit 1; }
[ -f target/vaultrail.jar ] || { echo "build first: ./mvnw package -DskipTests" >&2; exit 1; }
mkdir -p "$RESULTS_DIR"
work="$(mktemp -d)"
app=""
stop_app() { if [ -n "$app" ]; then kill "$app" 2>/dev/null || true; wait "$app" 2>/dev/null || true; app=""; fi; }
trap 'stop_app; rm -rf "$work"' EXIT

metric() { # metric NAME LABEL_PATTERN: sum of the matching samples
  curl -fsS "http://127.0.0.1:$MANAGEMENT_PORT/actuator/prometheus" \
    | awk -v name="$1" -v label="$2" 'index($0, name) == 1 && $0 ~ label { sum += $NF } END { printf "%d", sum }'
}

run_part() { # run_part LOCKING_MODE CONTENTION WALLETS
  local mode=$1 contention=$2 wallets=$3 file="$RESULTS_DIR/$1-$2.json" admin_password token report
  echo "== $mode, $contention ($wallets wallets, $CLIENTS clients)"
  psql -q -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d postgres \
    -c "DROP DATABASE IF EXISTS $BENCH_DB" -c "CREATE DATABASE $BENCH_DB"
  admin_password="$(openssl rand -hex 16)"
  DATABASE_URL="jdbc:postgresql://$DB_HOST:$DB_PORT/$BENCH_DB" DATABASE_USER="$DB_USER" DATABASE_PASSWORD="$PGPASSWORD" \
    REDIS_URL="$REDIS_URL" JWT_SECRET="$(openssl rand -hex 32)" LOCKING_MODE="$mode" \
    ADMIN_EMAIL=admin@example.test ADMIN_PASSWORD="$admin_password" PORT="$PORT" MANAGEMENT_PORT="$MANAGEMENT_PORT" \
    "$java" -Xms512m -Xmx512m -jar target/vaultrail.jar > "$work/app.log" 2>&1 &
  app=$!
  for _ in $(seq 120); do
    curl -fsS "http://127.0.0.1:$MANAGEMENT_PORT/actuator/health/readiness" > /dev/null 2>&1 && break
    kill -0 "$app" 2>/dev/null || { tail -20 "$work/app.log" >&2; exit 1; }
    sleep 0.5
  done

  BASE_URL="http://127.0.0.1:$PORT" LOCKING_MODE="$mode" CONTENTION="$contention" WALLETS="$wallets" \
    MEASURE_SECONDS="$SECONDS_PER_PART" RESULT_FILE="$work/k6.json" k6 run --quiet --no-usage-report bench/transfers.js

  token=$(curl -fsS -H 'Content-Type: application/json' "http://127.0.0.1:$PORT/api/v1/auth/login" \
    --data "{\"email\":\"admin@example.test\",\"password\":\"$admin_password\"}" | jq -r .accessToken)
  report=$(curl -fsS -H "Authorization: Bearer $token" "http://127.0.0.1:$PORT/api/v1/admin/reconciliation")
  # The conflict counters cover the whole part, warm-up included; k6's numbers do not.
  jq --argjson report "$report" \
     --argjson version "$(metric vaultrail_tx_conflicts_total 'reason="version"')" \
     --argjson deadlock "$(metric vaultrail_tx_conflicts_total 'reason="deadlock"')" \
     --argjson timeout "$(metric vaultrail_tx_conflicts_total 'reason="lock_timeout"')" \
     '. + {conflictsIncludingWarmup: {version: $version, deadlock: $deadlock, lockTimeout: $timeout},
           reconciliation: ($report | {clean, wallets, entries, mismatchedWallets, imbalanceByCurrency})}' \
     "$work/k6.json" > "$file"
  jq -c '{committedPerSecond, latencyMs, gaveUp503, conflictsIncludingWarmup, clean: .reconciliation.clean}' "$file"
  stop_app
  [ "$(jq '.reconciliation.clean and .allChecksPassed' "$file")" = true ] || { echo "part failed, see $file" >&2; exit 1; }
}

for mode in PESSIMISTIC OPTIMISTIC; do
  run_part "$mode" spread "$SPREAD_WALLETS"
  run_part "$mode" hot "$HOT_WALLETS"
done

cpu="$(sysctl -n machdep.cpu.brand_string 2>/dev/null || awk -F': ' '/model name/ {print $2; exit}' /proc/cpuinfo)"
jq -s --arg at "$(date -u +%FT%TZ)" --arg cpu "$cpu" --arg commit "$(git rev-parse --short HEAD)" \
  --arg postgres "$(psql -At -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d postgres -c 'SHOW server_version')" \
  '{measuredAt: $at, cpu: $cpu, postgres: $postgres, commit: $commit, parts: .}' \
  "$RESULTS_DIR"/{PESSIMISTIC,OPTIMISTIC}-{spread,hot}.json > "$RESULTS_DIR/summary.json"
echo "wrote $RESULTS_DIR/summary.json"
