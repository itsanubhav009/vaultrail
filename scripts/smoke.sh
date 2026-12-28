#!/usr/bin/env bash
# Walks through the main flow of a running service and checks every answer.
# Usage: [ADMIN_EMAIL=... ADMIN_PASSWORD=...] scripts/smoke.sh [base-url]     Needs curl and jq.
set -euo pipefail

base="${1:-http://127.0.0.1:8080}/api/v1"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

fail() { echo "FAIL: $*" >&2; exit 1; }
new_key() { echo "smoke-$RANDOM-$RANDOM-$RANDOM"; }

# call EXPECTED_STATUS METHOD PATH TOKEN KEY [BODY]: prints the body, keeps the headers in $work/headers
call() {
  local expected=$1 method=$2 path=$3 token=$4 key=$5 body=${6:-} status
  local args=(-sS -X "$method" -o "$work/body" -D "$work/headers" -w '%{http_code}' -H 'Content-Type: application/json')
  [ -n "$token" ] && args+=(-H "Authorization: Bearer $token")
  [ -n "$key" ] && args+=(-H "Idempotency-Key: $key")
  [ -n "$body" ] && args+=(--data "$body")
  status=$(curl "${args[@]}" "$base$path")
  [ "$status" = "$expected" ] || fail "$method $path answered $status, expected $expected: $(cat "$work/body")"
  cat "$work/body"
}

login() { call 200 POST /auth/login "" "" "$(jq -nc --arg e "$1" --arg p "$2" '{email:$e,password:$p}')" | jq -r .accessToken; }
expect() { [ "$1" = "$2" ] || fail "$3: got $1, expected $2"; echo "ok: $3"; }

run="$RANDOM$RANDOM"
password="smoke-password-$run"
for name in alice bob; do
  call 201 POST /auth/register "" "" "{\"email\":\"$name-$run@example.test\",\"password\":\"$password\"}" > /dev/null
done
alice=$(login "alice-$run@example.test" "$password")
bob=$(login "bob-$run@example.test" "$password")
from=$(call 201 POST /wallets "$alice" "" '{"currency":"INR"}' | jq -r .id)
to=$(call 201 POST /wallets "$bob" "" '{"currency":"INR"}' | jq -r .id)
echo "ok: registered and logged in two users"

expect "$(call 201 POST "/wallets/$from/top-ups" "$alice" "$(new_key)" '{"amountMinor":10000}' | jq .wallet.balanceMinor)" 10000 "top-up"

key=$(new_key)
transfer="{\"fromWalletId\":\"$from\",\"toWalletId\":\"$to\",\"amountMinor\":2500}"
first=$(call 201 POST /transfers "$alice" "$key" "$transfer")
second=$(call 201 POST /transfers "$alice" "$key" "$transfer")
grep -qi '^idempotent-replayed: true' "$work/headers" || fail "the second answer is not marked as a replay"
expect "$second" "$first" "a repeated transfer is replayed"
expect "$(call 422 POST /transfers "$alice" "$key" "${transfer/2500/9999}" | jq -r .code)" IDEMPOTENCY_KEY_REUSED "key reuse is refused"

payment=$(call 201 POST /payments "$alice" "$(new_key)" "{\"payerWalletId\":\"$from\",\"payeeWalletId\":\"$to\",\"amountMinor\":1000}" | jq -r .id)
expect "$(call 200 POST "/payments/$payment/capture" "$bob" "$(new_key)" | jq -r .status)" CAPTURED "authorize and capture"
expect "$(call 201 POST "/payments/$payment/refunds" "$bob" "$(new_key)" '{"amountMinor":400}' | jq -r .status)" PARTIALLY_REFUNDED "partial refund"

expect "$(call 200 GET "/wallets/$from" "$alice" "" | jq .balanceMinor)" 6900 "sender's balance"
expect "$(call 200 GET "/wallets/$to" "$bob" "" | jq .balanceMinor)" 3100 "recipient's balance"
call 404 GET "/wallets/$to" "$alice" "" > /dev/null
echo "ok: another user's wallet is not visible"

if [ -n "${ADMIN_EMAIL:-}" ] && [ -n "${ADMIN_PASSWORD:-}" ]; then
  admin=$(login "$ADMIN_EMAIL" "$ADMIN_PASSWORD")
  expect "$(call 200 GET /admin/reconciliation "$admin" "" | jq .clean)" true "the ledger reconciles"
fi
echo "smoke test passed"
