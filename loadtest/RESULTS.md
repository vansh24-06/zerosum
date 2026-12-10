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

Two runs on the same machine, each on a fresh stack: **before** (one event per relay transaction) and
**after** (batched relay, commit "Batch the outbox relay"). `results/summary.json` is the *after* run.

| Metric | Before | After |
|---|---|---|
| HTTP requests (0 failed in both) | 44,145 (716 req/s) | 39,598 (643 req/s) |
| Transfers created (201) | 37,505 (**608/s**) | 33,866 (**550/s**) |
| Idempotent replays (200), all returned the original | 5,250 | 4,789 |
| Refused, insufficient funds (422) | 1,187 | 740 |
| Transfer latency p50 / p90 / **p95** / max | 70 / 150 / **183** / 540 ms | 76 / 165 / **201** / 1,620 ms |
| Hot-account latency p95 | 200 ms | 219 ms |
| **Outbox backlog when k6 stopped** | **34,150** | **0** (peak during the run: 600) |
| **Event lag** (written to the outbox → acked by Kafka) | up to **about 6 min** | p50 **0.3 s**, p95 **1.0 s**, max **1.6 s** |
| Events published per second during the run | about 99 | 563 (= the write rate, 564/s) |

The API numbers are about 10% lower in the *after* run. One run each can't separate noise from cost: the
relay now does more work at the same time as the API (same CPU, same Postgres), so some of it may be real.

## Correctness checks (all passed, both runs)

- Sum of all 50 wallet balances after the run = sum put in (1,180,000 paise); no wallet negative (k6 teardown)
- Whole ledger: debits = credits; every single transaction balances (Postgres)
- No wallet overdrawn; no idempotency key moved money twice (Postgres)
- No deadlocks or server errors: `http_req_failed` = 0%
- Kafka holds exactly 2 records per outbox event (before: 75,010 = 2 × 37,505; after: 67,732 = 2 × 33,866):
  none lost

## Relay capacity (draining a backlog)

The live run above shows the relay keeping up, not its ceiling. To measure the ceiling: run the same
60 s load with the relay switched off (`ledger.outbox.enabled=false`), then switch it on and time the drain.

| | Before | After |
|---|---|---|
| Drain rate | 100 events/s (9.9 ms per event) | **517 events/s** (36,373 events in 70.4 s, 0 failures) |

**Where the old time went** (measured on this machine): one database transaction per event, with a commit
that waits for the disk (about 5.8 ms on Docker Desktop), plus the Kafka 4 client's default `linger.ms=5`,
which held every send for 5 ms before the relay could wait for its ack. Setting only `linger.ms=0` took
it from 100 to 201 events/s; batching removes the per-event commit.

**What limits it now: the hot wallet.** It is in 30% of these events (10,968 of 36,373). To keep each
account in order even when a send fails, the relay sends an account's next record only after the previous
one is acked, so the hot wallet's records go one after another (about 156/s here) while other accounts'
records are sent in parallel alongside them. A workload without one dominant account would drain faster.
Going faster would mean relaxing that: pipelining an account's records and trusting the idempotent
producer's ordering, which can reorder only when a send fails for good. Not needed at this load.

## Phase 7: the cost of the risk checks

Every new transfer now runs the risk rules (kill switches, max amount, velocity, daily limit from the ledger,
new-payee cap) under the payer's lock, and two more indexes are written per transfer (debit entries by time,
transfers by payer and payee). Measured 2026-12-10 on the same laptop, each run on a fresh throwaway stack,
same k6 script: **before** = the commit just before Phase 7 (`aa93f3f`), built and run the same day.
`results/summary.json` is the *after (one query)* run.

Limits: production defaults (₹1,00,000 per transfer, ₹2,00,000 a day, ₹5,000 to a new payee in 24 h), except
velocity, switched off with `LEDGER_RISK_VELOCITY_WINDOW=0s` (the check still runs and reads its rows). The
hot scenario is one wallet paying out many times a second on purpose; the default 10 per minute would refuse
nearly all of it and measure refusals, not cost. No transfer was refused by a risk rule in either Phase 7 run
(k6 counts them separately as `transfers_refused_risk`).

| Metric | Before | After (6 queries) | After (one query) |
|---|---|---|---|
| Transfers created (201) | 35,581 (**578/s**) | 30,093 (489/s) | 32,048 (**520/s**, −10%) |
| HTTP requests (0 failed in all three) | 41,279 (671/s) | 35,339 (574/s) | 37,472 (608/s) |
| Transfer latency p50 / p90 / **p95** / max | 75 / 160 / **194** / 636 ms | 88 / 185 / **226** / 921 ms | 84 / 172 / **211** / 767 ms |
| Hot-wallet latency p95 | 212 ms | 248 ms | 230 ms |
| Refused, insufficient funds / by a risk rule | 743 / – | 893 / 0 | 698 / 0 |

**What the first version cost, and the fix.** The rules first read their inputs with six separate queries
(pause, freeze, velocity, spent today, first transfer to the payee, total to the payee). They run while the
payer's row lock is held, and every other transfer from that wallet queues behind it: six round trips inside
the critical section, felt most on the hot wallet. Reading all six in one statement (`RiskRepository.inputs`)
took throughput from 489/s back to 520/s.

**What is left (about 10%)** is the work itself: one more statement per transfer, under the lock, and two
more index entries per transfer. That is the price of computing limits from the ledger rather than a counter.
One run of each on a shared laptop can't separate a few percent from noise (earlier runs here varied by about
10%), so read it as "about a tenth", not a precise figure.

**Correctness, all three runs:** sum of balances unchanged (1,180,000 paise), no wallet negative, whole ledger
balanced, no idempotency key moved money twice, and Kafka held 2 records per outbox event.
