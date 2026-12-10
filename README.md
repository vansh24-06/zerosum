# Zerosum

[![CI](https://github.com/vansh24-06/zerosum/actions/workflows/ci.yml/badge.svg)](https://github.com/vansh24-06/zerosum/actions/workflows/ci.yml)

A double-entry payments ledger: a mini UPI-style backend in Java 21, Spring Boot 4, PostgreSQL 16 and Kafka.
The name is its core rule: in every transaction, debits minus credits sum to zero, and Postgres refuses any that don't.

- **Exact money:** integer paise, never floating point
- **Append-only:** balances are the sum of entries; Postgres rejects edits, deletes and unbalanced postings
- **Safe transfers:** idempotency keys, account locks in a fixed order, overdraft checks
- **Lifecycle:** hold, complete, fail, expire or reverse, with an audit trail
- **Events:** transactional outbox to Kafka, at-least-once, in order per account
- **Reconciliation:** daily check against a settlement file; mismatches become exceptions
- **Access control:** JWT login; users spend only from wallets they own
- **Risk engine:** per-transfer, daily and velocity limits computed from the ledger, a cooling-off cap for new
  payees, and audited kill switches (freeze a wallet, pause all transfers)
- **Web UI:** React + TypeScript wallets, statements, transfers and an admin view, served by nginx

A learning project, built phase by phase, each phase ending in a test that proves it.

## Architecture

```mermaid
flowchart LR
    browser([Browser])
    client([Client / curl / k6])
    ui[nginx<br/>React UI + /api proxy]

    subgraph app [Spring Boot app]
        sec[Security filter<br/>JWT check, roles]
        ctl[Controllers<br/>+ AccessGuard ownership]
        svc[Services<br/>Transfer + risk checks,<br/>Journal, Reconciliation]
        relay[Outbox relay<br/>every 1s]
        expiry[Hold expiry job<br/>every 30s]
        recon[Reconciliation job<br/>02:00 IST]
    end

    subgraph pg [PostgreSQL 16]
        ledger[(accounts<br/>ledger_entries<br/>transfers + events<br/>risk decisions + kill switches)]
        outbox[(outbox)]
    end

    kafka[[Kafka<br/>zerosum.account-events<br/>key = account id]]
    files[/settlement files/]

    browser --> ui -->|/api/* without the prefix| sec
    client -->|HTTP + Bearer token| sec --> ctl --> svc
    svc -->|one transaction: entries + event + outbox row| ledger
    svc --> outbox
    relay -->|claim a batch of due rows| outbox
    relay -->|send the batch, wait for all acks, mark sent| kafka
    expiry --> svc
    recon --> files
    recon --> ledger
```

Every money movement is one Postgres transaction that writes the balanced ledger entries, the transfer's
new event, and an outbox row together. The relay later copies outbox rows to Kafka.

## Run it

Needs Docker. (For the tests: JDK 21 too.)

```bash
cp .env.example .env                 # then set real values; .env is gitignored
openssl rand -base64 32              # paste the output into LEDGER_JWT_SECRET in .env
docker compose up -d --build --wait  # UI on localhost:3000, API on localhost:8080, Postgres, Kafka
scripts/smoke.sh                     # end-to-end check with curl: login, transfer, retry, Kafka
docker compose down                  # add -v to also delete the data volumes
```

| Command | What it does |
|---|---|
| `./mvnw test` | All 163 tests, against throwaway Postgres and Kafka containers (Testcontainers) |
| `./mvnw spring-boot:test-run` | The app on localhost:8080 with its own throwaway Postgres |
| `loadtest/run.sh` | k6 load test against the Compose stack, then ledger invariants in Postgres |
| `cd ui && npm test` | The UI's 23 Vitest + React Testing Library tests (no browser or backend needed) |
| `cd ui && npm run dev` | The UI with hot reload on localhost:5173, proxying `/api` to localhost:8080 |

CI runs the backend suite, the UI tests and type-checked build, and builds both Docker images on every
push and pull request.

## Web UI

| | |
|---|---|
| ![Wallets with balances](docs/screenshots/wallets.png) | ![Statement with Load more](docs/screenshots/statement.png) |
| **Wallets**: your wallets with balances; open a new one. | **Statement**: newest first, 20 lines at a time; "Load more" follows `nextCursor`. |
| ![Send money, overdraft refused](docs/screenshots/send-overdraft.png) | ![Admin view](docs/screenshots/admin.png) |
| **Send money**: an overdraft is refused with the server's reason. | **Admin**: latest reconciliation, recent transfers by state, reversals with reasons. (Taken before Phase 7: the page now starts with the kill switches and recent risk decisions.) |
| ![Login after the session expired](docs/screenshots/login-expired.png) | |
| **Session expiry**: after 15 minutes you are sent back to log in, with this message. | |

**Run it.** `docker compose up -d --build --wait`, then open <http://localhost:3000> (`UI_PORT` in `.env`
changes the port). Sign up, open a wallet, and fund it as the admin: a new wallet starts at ₹0.00 and only an
admin can post top-ups. With `$ADMIN_TOKEN` and the `$CASH` account from
[A transfer, step by step](#a-transfer-step-by-step), top up wallet #7 (the number on the wallet's card)
with ₹5,000.00:

```bash
curl -s -X POST $B/ledger-transactions -H "$J" -H "Authorization: Bearer $ADMIN_TOKEN" -d "{
  \"description\": \"top-up\",
  \"lines\": [{\"accountId\": $CASH, \"direction\": \"DEBIT\",  \"amountPaise\": 500000},
            {\"accountId\": 7,     \"direction\": \"CREDIT\", \"amountPaise\": 500000}]}"
```

For development, run the API with `./mvnw spring-boot:test-run` and the UI with `cd ui && npm install && npm run dev`
(<http://localhost:5173>; set `API_URL` if the API isn't on localhost:8080).

**How it works**

- **One origin, no CORS.** The browser only talks to nginx (or Vite's dev server), which forwards `/api/*` to
  the app without the prefix. Same origin means the API needs no CORS configuration.
- **Token in memory only.** The JWT lives in React state, never in `localStorage` or a cookie, so an injected
  script can't read it from storage; nginx also sends a strict Content-Security-Policy. A timer set from
  `expiresIn`, and any 401, end the session and show *"Your session expired (sessions last 15 minutes)"*.
- **No double sends.** The transfer form creates an `Idempotency-Key` per attempt and reuses it for every retry
  of the same form, so a double click, timeout or lost response replays the first transfer instead of moving
  money again (the UI says *"Already sent"*). Success, or editing any field, starts a new attempt.
- **Paise everywhere.** The UI sends and receives integer paise. Typed rupees are parsed with string and integer
  arithmetic (never `parseFloat`), and amounts are formatted as rupees only on screen.
- **Admin only by role.** The Admin link shows only for the `ADMIN` role from the token; the server enforces the
  role on every admin request regardless.
- **Risk refusals in plain words.** A 422 with a risk `code` gets a heading ("Daily limit reached.", "This wallet
  is frozen.", "New payee limit."...), the server's detail with the numbers, and a note that no money moved.
- **Kill switches on the admin page.** Pause or resume all transfers, freeze or unfreeze a wallet by number;
  each needs a reason. The page shows who flipped each switch, when and why, the frozen wallets, and the most
  recent refused transfers.

## API

Every endpoint except register, login and health needs `Authorization: Bearer <token>`.
No token or a bad one is **401**; a valid token without permission is **403**.

| Method | Path | Who | Purpose |
|---|---|---|---|
| POST | `/auth/register` | anyone | Sign up (always a plain user) |
| POST | `/auth/login` | anyone | Get a 15-minute token |
| POST | `/accounts` | user, admin | Open an account (users: own wallets only) |
| GET | `/accounts?ownerUserId=&limit=50&cursor=…` | user, admin | Accounts with balances, newest first: `{items, nextCursor}` (users: own only) |
| GET | `/accounts/{id}`, `/{id}/balance` | owner, admin | Details, balance |
| GET | `/accounts/{id}/entries?limit=50&cursor=…` | owner, admin | Statement, newest first, a page at a time: `{entries, nextCursor}`; each line has its transaction's `description` |
| POST | `/ledger-transactions` | admin | Raw balanced posting (top-ups, fees); no overdraft check |
| POST | `/transfers` | payer's owner | Transfer; needs `Idempotency-Key`; `"hold": true` starts it as pending |
| GET | `/transfers?accountId=&status=&limit=50&cursor=…` | user, admin | Transfers newest first: `{items, nextCursor}` (users: ones they pay or receive) |
| GET | `/transfers/{id}`, `/{id}/events` | payer, payee, admin | Status and audit trail |
| POST | `/transfers/{id}/complete`, `/fail`, `/reverse` | admin | Settle a hold, refund it, or reverse a payment |
| GET | `/reconciliations?limit=50&cursor=…` | admin | Reconciled days, newest first, with match and exception counts: `{items, nextCursor}` (cursor is a date) |
| POST, GET | `/reconciliations/{date}` | admin | Reconcile a day (safe to rerun); read the result |
| POST | `/reconciliations/{date}/simulated-file` | admin | Write a fake settlement file with chosen errors |
| GET | `/admin/risk-decisions?limit=50&cursor=…` | admin | Refused transfers, newest first: who, what, rule, reason, when |
| GET | `/admin/risk/status` | admin | Are transfers paused; which wallets are frozen (with admin, reason, time) |
| POST | `/admin/wallets/{id}/freeze`, `/unfreeze` | admin | Freeze or unfreeze a wallet; body `{"reason": "…"}` |
| POST | `/admin/transfers/pause`, `/resume` | admin | Pause or resume every transfer; body `{"reason": "…"}` |
| GET | `/actuator/health` | anyone | Health check |

Errors are [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457) problem-details JSON:
400 bad input, 404 not found, 409 illegal state change, 422 insufficient funds, reused key or a risk refusal.
A risk refusal adds a stable `code`:

```json
{"title": "Refused by risk check", "status": 422, "code": "DAILY_LIMIT",
 "detail": "₹1900.00 out of this wallet today already; ₹200.00 more would pass the daily limit of ₹2000.00"}
```

### Risk limits

Set in `application.yaml` (`ledger.risk.*`), or with the environment variables (in `.env` for Compose).
Amounts are paise. Changing one needs a restart.

| Code | Rule | Default | Variable |
|---|---|---|---|
| `TRANSFERS_PAUSED` | An admin paused all transfers | | |
| `WALLET_FROZEN` | An admin froze the payer's wallet (it may still receive) | | |
| `MAX_AMOUNT` | One transfer above the maximum | ₹1,00,000 | `LEDGER_RISK_MAX_TRANSFER_PAISE` |
| `VELOCITY` | More than N transfers from one wallet in a sliding window | 10 per 60 s | `LEDGER_RISK_VELOCITY_MAX_TRANSFERS`, `_WINDOW` |
| `DAILY_LIMIT` | Money out of one wallet today (midnight to midnight, India) plus this transfer | ₹2,00,000 | `LEDGER_RISK_DAILY_OUTGOING_PAISE` |
| `NEW_PAYEE_CAP` | Total to a payee in the first 24 h after the first transfer to them | ₹5,000 | `LEDGER_RISK_NEW_PAYEE_CAP_PAISE`, `_PERIOD` |

Rules are checked in this order and the first that fails is reported. Every refusal is stored in
`risk_decisions` and writes nothing to the ledger; its idempotency key stays free for a later retry. A retry of
a transfer that already succeeded is not checked again (no money moves).

### A transfer, step by step

Runs top to bottom as is; each id is read from the response that created it.

```bash
B=http://localhost:8080; J='Content-Type: application/json'
token() { sed 's/.*"accessToken":"\([^"]*\)".*/\1/'; }  # the token from a login response
id()    { sed 's/^{"id":\([0-9]*\),.*/\1/'; }          # the id from a created account

# Alice and Bob sign up and log in
for u in alice bob; do
  curl -s -X POST $B/auth/register -H "$J" -d "{\"username\":\"$u\",\"password\":\"correct-horse-$u\"}"; echo
done
ALICE_TOKEN=$(curl -s -X POST $B/auth/login -H "$J" -d '{"username":"alice","password":"correct-horse-alice"}' | token)
BOB_TOKEN=$(curl -s -X POST $B/auth/login -H "$J" -d '{"username":"bob","password":"correct-horse-bob"}' | token)
# The admin from .env logs in the same way
ADMIN_TOKEN=$(curl -s -X POST $B/auth/login -H "$J" -d '{"username":"admin","password":"<LEDGER_ADMIN_PASSWORD>"}' | token)

# Each opens a wallet: a LIABILITY account, money the bank owes its owner
ALICE=$(curl -s -X POST $B/accounts -H "$J" -H "Authorization: Bearer $ALICE_TOKEN" \
  -d '{"code":"wallet:alice","name":"Alice","type":"LIABILITY"}' | id)
BOB=$(curl -s -X POST $B/accounts -H "$J" -H "Authorization: Bearer $BOB_TOKEN" \
  -d '{"code":"wallet:bob","name":"Bob","type":"LIABILITY"}' | id)

# Once: the admin opens the bank's cash account, an ASSET: money that came in from outside
CASH=$(curl -s -X POST $B/accounts -H "$J" -H "Authorization: Bearer $ADMIN_TOKEN" \
  -d '{"code":"cash","name":"Cash","type":"ASSET"}' | id)

# The admin tops up Alice with ₹500.00: debit cash, credit her wallet. Amounts are in paise.
curl -s -X POST $B/ledger-transactions -H "$J" -H "Authorization: Bearer $ADMIN_TOKEN" -d "{
  \"description\": \"top-up\",
  \"lines\": [{\"accountId\": $CASH,  \"direction\": \"DEBIT\",  \"amountPaise\": 50000},
            {\"accountId\": $ALICE, \"direction\": \"CREDIT\", \"amountPaise\": 50000}]}"; echo

# Alice pays Bob ₹123.45. Retrying with the same key returns the same transfer (200, Idempotency-Replayed: true).
curl -s -X POST $B/transfers -H "$J" -H "Authorization: Bearer $ALICE_TOKEN" -H "Idempotency-Key: 7f3c-dinner" \
  -d "{\"fromAccountId\": $ALICE, \"toAccountId\": $BOB, \"amountPaise\": 12345, \"description\": \"dinner\"}"; echo

curl -s $B/accounts/$ALICE/balance -H "Authorization: Bearer $ALICE_TOKEN"; echo
# {"accountId":…,"balancePaise":37655,"display":"₹376.55","currency":"INR"}
```

`scripts/smoke.sh` runs this whole flow with assertions.

## Design decisions

**Double-entry.** Every movement is a transaction of two or more entries whose debits equal their credits,
so money is moved, never created. Java checks this for a friendly 422, and a deferred Postgres trigger
checks it again at commit, so even raw SQL can't break it.

**Append-only.** Triggers reject `UPDATE`, `DELETE` and `TRUNCATE` on ledger entries, transfers and their
events. Balances are never stored; they are always `SUM(entries)`. Mistakes are fixed by new reversing
entries, so the history is the audit trail. A transfer's status is its latest event row.

**Idempotency.** A client that times out retries with the same `Idempotency-Key`. The key is inserted in
the same transaction as the money; a concurrent duplicate waits on the unique constraint, then gets the
original transfer back. A failed transfer rolls back its key, so it can be retried. Keys are scoped to the
user: the same key from two users is two transfers, and nobody can probe for another user's keys.

**Statements are paginated by cursor.** `GET /accounts/{id}/entries` returns up to `limit` entries (default
50, max 200), newest first, plus `nextCursor`; pass it as `cursor` for the next page, until it is null.

**Lock ordering.** A transfer locks both accounts with `SELECT ... FOR UPDATE ORDER BY id` *before* checking
the balance (check-then-lock would allow a double spend). Every path locks in id order, so A→B and B→A can't
deadlock. `LockOrderTest` proves it with 32 threads, and fails if the order is broken on purpose.

**Transactional outbox.** The event is a row written in the same transaction as the change, so there's never
an event without the change, or a change without its event. A relay publishes to Kafka, keyed by account,
and marks the row sent only after the broker's ack: at-least-once, deduplicated by `eventId`. An event waits
while an older one for either of its accounts is unsent, so each account's stream is in order.

**Risk checks before money moves.** Every new transfer passes the rules above inside its transaction, after
both wallets are locked and before the funds check and any ledger write. Limits are computed from the ledger
(the wallet's debit entries since midnight; its latest transfers; what it has sent a payee), never from a
counter that could drift, and under the payer's lock, so two parallel transfers can't both slip under a limit.
A refusal rolls back, then is recorded in a short transaction of its own. Kill switches are append-only event
rows with the admin and a reason, so they survive restarts; a freeze takes the wallet's lock, so it applies
at an exact point.

**JDBC, not JPA.** Every statement is hand-written SQL (`JdbcClient`). An ORM's automatic `UPDATE`s fight an
append-only design, and the guarantees here live in exact SQL: locks, `RETURNING`, constraints.

**Tests on real infrastructure.** Testcontainers starts real Postgres and Kafka, because the guarantees live
in triggers, locks and broker acks that a mock can't prove.

More detail, phase by phase: [docs/CONCEPTS.md](docs/CONCEPTS.md).

## Load test

k6, 60 s, 60 concurrent users on one laptop (app, Postgres, Kafka and k6 all on the same machine).
Mixes transfers across 49 wallets, a hot wallet that everyone pays, and concurrent retries of shared
idempotency keys. Full write-up: [loadtest/RESULTS.md](loadtest/RESULTS.md).

| Throughput | p95 latency | Hot-account p95 | Errors | Event lag to Kafka (p95 / max) |
|---|---|---|---|---|
| 550 transfers/s (643 req/s) | 201 ms | 219 ms | 0 | 1.0 s / 1.6 s |

Before the relay was batched: 608 transfers/s, p95 183 ms, and events reached Kafka up to about 6 minutes late.

**With the Phase 7 risk checks** (same day, same machine, both builds): 578 → 520 transfers/s (about −10%),
p95 194 → 211 ms, still 0 errors and 0 risk refusals at default limits (velocity off for the hot wallet).
Reading every rule's input in one statement under the payer's lock, instead of six, recovered a third of the
first version's cost ([details](loadtest/RESULTS.md#phase-7-the-cost-of-the-risk-checks)).

After the run: the sum of all balances was unchanged, no wallet was negative, debits equalled credits
across the ledger, no idempotency key moved money twice, and Kafka held every event.

## Known limits

- **Kafka relay throughput is bounded by the busiest account.** The relay publishes in batches (up to
  `ledger.outbox.batch-size`, default 500, per transaction). Under the load test it keeps up with the API
  (about 560 events/s; event lag p95 1.0 s, max 1.6 s; it was about 99 events/s and 6 minutes behind before
  batching). Draining a backlog it reaches about 517 events/s. One account's records are sent one after
  another, each after the previous one's ack, so a single very hot account caps the rate
  ([details](loadtest/RESULTS.md#relay-capacity-draining-a-backlog)).
- **Tokens can't be revoked** before they expire (15 minutes). No refresh tokens, no login rate limiting.
- **Single node.** Compose runs one Postgres and one Kafka broker (replication factor 1): no high availability.
  The app serves plain HTTP; put TLS in front of it.
- **Statements page backwards only**, from the newest entry, by id. No date filter or page count.
- **Idempotency keys are kept forever** (no expiry). Keys used before per-user scoping are attributed to the
  payer wallet's owner, including any an admin sent on the owner's behalf.
- **INR only.** Sent outbox rows are kept, not archived. Holds created before hold expiry existed never expire.
- **Simulated bank side**: the settlement file is generated, not received from a real bank.
- **The daily limit counts gross outflow.** Every debit since midnight counts: a hold that failed and was
  refunded, a reversal out of the wallet, a back-office withdrawal. Money coming back does not free up the
  limit. The alternative, netting refunds and reversals out, is friendlier but more rules to get right and
  lets someone cycle money past the limit ([why](docs/CONCEPTS.md#phase-7-risk-engine-limits-cooling-off-kill-switches)).
  The new-payee cap counts the same way.
- **Risk limits are global**, the same for every wallet, set in config and changed by a restart. No per-user
  limits or admin overrides. Only refusals are recorded, not allowed transfers.
- **The global pause is not instant for transfers already being checked.** It is read without a lock, so a
  transfer past its check when the pause commits still completes. A wallet freeze is exact (it takes the
  wallet's lock).
- **UI:** reloading the page logs you out (the token is only in memory). Admins can flip the kill switches there;
  top-ups, settling holds and reversals are still API calls.

## Roadmap

- [x] 0-1. Setup and double-entry ledger
- [x] 2. Safe transfers
- [x] 3. Transfer state machine, reversals, audit trail
- [x] 4. Transactional outbox → events
- [x] 5. Daily reconciliation against a simulated settlement file
- [x] Hardening: JWT auth and ownership, hold expiry, lock-order proof, Kafka publisher
- [x] 6. Docker image, Compose stack, CI, load test
- [x] 7. Risk engine: limits from the ledger, cooling-off for new payees, kill switches
- [x] Dashboard / UI: React + TypeScript, served by nginx in Compose
