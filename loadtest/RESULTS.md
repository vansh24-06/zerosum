# Load test results

Run with `loadtest/run.sh` (k6 2.4.0) against a fresh `docker compose up` stack, 2026-12-09.
Raw k6 summary: [`results/summary.json`](results/summary.json).

**Machine:** one laptop, Intel i5-13450HX (16 threads), 24 GB RAM, Windows 11 + Docker Desktop
(16 CPUs, 11.5 GB for Docker). k6, the app, Postgres and Kafka all share it, so these are
*relative* numbers for this setup, not a capacity claim.

## Workload (60 s, 60 virtual users at once)

| Scenario | VUs | What it does |
|---|---|---|
| `spread` | 30 | Random wallet pays a random other wallet, 1 to 2,000 paise: contention spread over 49 accounts |
| `hot` | 20 | Every wallet pays one hot wallet, and it pays them back: all lock the same row |
| `retries` | 10 | Groups of 3 concurrent iterations share an `Idempotency-Key` and each resends it once |

Setup: 50 users sign up and log in; each opens their own wallet; an admin funds them all in one
balanced posting (₹200.00 each, ₹2,000.00 for the hot wallet). Balances are small on purpose, so
overdraft attempts are common.

## Results

| Metric | Value |
|---|---|
| HTTP requests | 44,145 (**716 req/s**), 0 failed |
| Transfers created (201) | 37,505 (**608 transfers/s**) |
| Idempotent replays (200) | 5,250, every one returned the original transfer |
| Refused, insufficient funds (422) | 1,187 |
| Transfer latency p50 / p90 / **p95** / max | 70 / 150 / **183** / 540 ms |
| Hot-account latency p95 | **200 ms** |

## Correctness checks (all passed)

- Sum of all 50 wallet balances after the run = sum put in (1,180,000 paise); no wallet negative (k6 teardown)
- Whole ledger: debits = credits; every single transaction balances (Postgres)
- No wallet overdrawn; no idempotency key moved money twice (Postgres)
- No deadlocks or server errors: `http_req_failed` = 0%
- Kafka holds 75,010 records = exactly 2 × 37,505 outbox events: none lost

## Finding: the Kafka relay lags under sustained load

At the end of the 60 s run, 34,150 events were still waiting in the outbox. The relay then drained
them in **345 s (about 99 events/s)** while the API had been writing about 608/s. Nothing is lost (the outbox is
durable and the check above passed), but events reach Kafka minutes late under this load.

Why: one relay thread handles one event per database transaction and waits for Kafka's ack before the
next (about 10 ms per event). Fixes, not yet done: claim and send a batch per transaction, set the producer's
`linger.ms=0` (we wait for every send anyway), and run several relays (per-account ordering still holds).
