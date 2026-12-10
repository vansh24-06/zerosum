#!/usr/bin/env bash
# Load test against the running Compose stack, then the ledger invariants straight in Postgres.
#
#   LEDGER_RISK_VELOCITY_WINDOW=0s docker compose up -d --build --wait
#   loadtest/run.sh                    # DURATION=120s USERS=100 loadtest/run.sh to change the load
#
# The velocity limit (10 transfers per wallet per minute by default) is switched off for the run: the "hot"
# scenario is one wallet paying out many times a second on purpose, and would otherwise be refused almost
# every time. A 0s window still runs the check, so its cost is measured; the other limits stay at defaults.
#
# COMPOSE_PROJECT_NAME selects another Compose project (default: zerosum), e.g. a throwaway stack.
#
# k6 runs in Docker on the Compose network (no install needed) and talks to the app as http://app:8080.
# The summary (throughput, latency percentiles) is written to loadtest/results/summary.json.
set -euo pipefail
cd "$(dirname "$0")/.."
set -a; . ./.env; set +a

# Git Bash on Windows: give Docker a Windows path, and don't let MSYS rewrite /scripts/... (no-op elsewhere).
HOST_DIR=$(pwd -W 2>/dev/null || pwd)
export MSYS_NO_PATHCONV=1
mkdir -p loadtest/results

docker run --rm -i --network "${COMPOSE_PROJECT_NAME:-zerosum}_default" \
  -v "$HOST_DIR/loadtest:/scripts" \
  -e BASE_URL=http://app:8080 \
  -e ADMIN_USERNAME="$LEDGER_ADMIN_USERNAME" -e ADMIN_PASSWORD="$LEDGER_ADMIN_PASSWORD" \
  -e DURATION="${DURATION:-60s}" -e USERS="${USERS:-50}" \
  grafana/k6:2.4.0 run --summary-export=/scripts/results/summary.json /scripts/transfers.js

echo "--- ledger invariants (Postgres) ---"
psql() { docker compose exec -T postgres psql -qtA -U "$POSTGRES_USER" -d "$POSTGRES_DB" "$@"; }
docker compose exec -T postgres psql -q -U "$POSTGRES_USER" -d "$POSTGRES_DB" < loadtest/invariants.sql

# The relay publishes in the background; wait for it to catch up, and time it.
echo "--- waiting for the outbox to drain to Kafka ---"
start=$(date +%s); before=$(psql -c "SELECT COUNT(*) FROM outbox WHERE sent_at IS NULL")
while [ "$(psql -c "SELECT COUNT(*) FROM outbox WHERE sent_at IS NULL")" -gt 0 ]; do
  [ $(( $(date +%s) - start )) -lt "${DRAIN_TIMEOUT:-900}" ] || { echo "FAIL: outbox not drained"; exit 1; }
  sleep 5
done
secs=$(( $(date +%s) - start ))
echo "drained $before events in ${secs}s"

# No event lost: every outbox event is one record per wallet (2), so Kafka must hold at least 2x as many.
# (More is allowed: at-least-once may redeliver.) kafka-get-offsets sums each partition's end offset.
events=$(psql -c "SELECT COUNT(*) FROM outbox")
records=$(docker compose exec -T kafka /opt/kafka/bin/kafka-get-offsets.sh --bootstrap-server localhost:9092 \
  --topic zerosum.account-events | awk -F: '{ s += $3 } END { print s }')
echo "outbox events: $events, Kafka records: $records (need >= $((2 * events)))"
[ "$records" -ge $((2 * events)) ] || { echo "FAIL: events missing from Kafka"; exit 1; }
echo "OK"
