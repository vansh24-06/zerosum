#!/usr/bin/env bash
# End-to-end smoke test against the running Compose stack, using only curl:
# sign up two users, log in, open wallets, top up as admin, transfer, retry with the same
# Idempotency-Key, check 401/403, check balances, and check the event reached Kafka.
#
#   docker compose up -d --build --wait
#   scripts/smoke.sh
set -euo pipefail
cd "$(dirname "$0")/.."
set -a; . ./.env; set +a
BASE=${BASE_URL:-http://localhost:8080}
RUN=$(date +%s)

fail() { echo "FAIL: $*" >&2; exit 1; }
# Extracts a top-level field from a JSON response (enough for these flat responses; no jq needed).
field() { sed -n "s/.*\"$1\":\"\{0,1\}\([^,\"}]*\).*/\1/p" | head -1; }
# Prints the HTTP status, writes the body to $BODY.
BODY=$(mktemp); trap 'rm -f "$BODY"' EXIT
call() { curl -s -o "$BODY" -w '%{http_code}' "$@"; }
expect() { local want=$1; shift; local got; got=$(call "$@"); [ "$got" = "$want" ] || fail "$* -> $got (wanted $want): $(cat "$BODY")"; }
json() { printf -- '-H\nContent-Type: application/json\n-d\n%s' "$1"; }

echo "1. health";            expect 200 "$BASE/actuator/health"
grep -q '"status":"UP"' "$BODY" || fail "not UP"

echo "2. register + login";
for u in alice bob; do
  expect 201 -X POST "$BASE/auth/register" -H 'Content-Type: application/json' \
    -d "{\"username\":\"$u$RUN\",\"password\":\"password-$u-$RUN\"}"
  expect 200 -X POST "$BASE/auth/login" -H 'Content-Type: application/json' \
    -d "{\"username\":\"$u$RUN\",\"password\":\"password-$u-$RUN\"}"
  declare "${u}_token=$(field accessToken < "$BODY")"
done
expect 200 -X POST "$BASE/auth/login" -H 'Content-Type: application/json' \
  -d "{\"username\":\"$LEDGER_ADMIN_USERNAME\",\"password\":\"$LEDGER_ADMIN_PASSWORD\"}"
admin_token=$(field accessToken < "$BODY")

echo "3. wallets (opened by their owners) and a cash account (admin)"
expect 201 -X POST "$BASE/accounts" -H "Authorization: Bearer $alice_token" -H 'Content-Type: application/json' \
  -d "{\"code\":\"wallet:alice$RUN\",\"name\":\"Alice\",\"type\":\"LIABILITY\"}"
alice_wallet=$(field id < "$BODY")
expect 201 -X POST "$BASE/accounts" -H "Authorization: Bearer $bob_token" -H 'Content-Type: application/json' \
  -d "{\"code\":\"wallet:bob$RUN\",\"name\":\"Bob\",\"type\":\"LIABILITY\"}"
bob_wallet=$(field id < "$BODY")
expect 201 -X POST "$BASE/accounts" -H "Authorization: Bearer $admin_token" -H 'Content-Type: application/json' \
  -d "{\"code\":\"cash:$RUN\",\"name\":\"Cash\",\"type\":\"ASSET\"}"
cash=$(field id < "$BODY")

echo "4. admin tops up Alice with Rs 500.00"
expect 201 -X POST "$BASE/ledger-transactions" -H "Authorization: Bearer $admin_token" -H 'Content-Type: application/json' \
  -d "{\"description\":\"top-up\",\"lines\":[{\"accountId\":$cash,\"direction\":\"DEBIT\",\"amountPaise\":50000},{\"accountId\":$alice_wallet,\"direction\":\"CREDIT\",\"amountPaise\":50000}]}"

TRANSFER="{\"fromAccountId\":$alice_wallet,\"toAccountId\":$bob_wallet,\"amountPaise\":12345,\"description\":\"dinner\"}"
echo "5. no token -> 401, Bob spending Alice's wallet -> 403"
expect 401 -X POST "$BASE/transfers" -H "Idempotency-Key: smoke-$RUN" -H 'Content-Type: application/json' -d "$TRANSFER"
expect 403 -X POST "$BASE/transfers" -H "Authorization: Bearer $bob_token" -H "Idempotency-Key: smoke-$RUN" \
  -H 'Content-Type: application/json' -d "$TRANSFER"

echo "6. Alice pays Bob Rs 123.45, then retries with the same key"
expect 201 -X POST "$BASE/transfers" -H "Authorization: Bearer $alice_token" -H "Idempotency-Key: smoke-$RUN" \
  -H 'Content-Type: application/json' -d "$TRANSFER"
transfer_id=$(field id < "$BODY")
expect 200 -X POST "$BASE/transfers" -H "Authorization: Bearer $alice_token" -H "Idempotency-Key: smoke-$RUN" \
  -H 'Content-Type: application/json' -d "$TRANSFER"
[ "$(field id < "$BODY")" = "$transfer_id" ] || fail "retry returned a different transfer"

echo "7. balances: money moved exactly once"
expect 200 "$BASE/accounts/$alice_wallet/balance" -H "Authorization: Bearer $alice_token"
[ "$(field balancePaise < "$BODY")" = 37655 ] || fail "alice balance $(cat "$BODY")"
expect 200 "$BASE/accounts/$bob_wallet/balance" -H "Authorization: Bearer $bob_token"
[ "$(field balancePaise < "$BODY")" = 12345 ] || fail "bob balance $(cat "$BODY")"

echo "8. the transfer event reached Kafka, once per wallet"
records=0
for _ in $(seq 1 15); do
  # MSYS_NO_PATHCONV: stops Git Bash on Windows rewriting /opt/... into a Windows path (no-op elsewhere).
  records=$(MSYS_NO_PATHCONV=1 docker compose exec -T kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server localhost:9092 \
      --topic zerosum.account-events --from-beginning --timeout-ms 5000 2>/dev/null \
    | grep -c "\"transferId\":$transfer_id," || true)
  [ "$records" -ge 2 ] && break
  sleep 2
done
[ "$records" -ge 2 ] || fail "expected 2 Kafka records for transfer $transfer_id, saw $records"

echo "OK: transfer $transfer_id from wallet $alice_wallet to $bob_wallet, $records Kafka records"
