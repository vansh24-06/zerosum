# Concepts, explained for interviews

Short notes on every idea used so far. Each section ends with a line you can say out loud.

---

## Phase 0: the Spring Boot skeleton

**Spring's job.** Spring is a container that creates your objects ("beans") and wires
them together. You write `AccountService(AccountRepository repo)` and Spring passes in
the repository. This is *dependency injection*: classes ask for what they need instead
of building it, so tests can swap in fakes and nothing is hard-wired.

**Spring Boot's job.** *Auto-configuration*: it sees the Postgres driver and
`spring-boot-starter-jdbc` on the classpath and builds a connection pool (HikariCP), a
`JdbcClient`, and a transaction manager for you. It sees Flyway and runs migrations on
startup. It sees Spring MVC and starts an embedded Tomcat.

**Stereotypes.** `@RestController` (HTTP layer), `@Service` (business logic,
transactions), `@Repository` (SQL). Layers only call downward: controller → service → repository.

**Flyway.** Schema changes are numbered SQL files (`V1__ledger_schema.sql`). Flyway
records which ran in `flyway_schema_history`, so every environment gets the same
schema in the same order. Never edit a migration that has run; add `V2__...`.

**Testcontainers.** Tests start a real Postgres in Docker instead of using H2 or mocks.
Our triggers, `RETURNING`, and `FILTER` clauses are Postgres-specific; an in-memory DB
would give false confidence. `@ServiceConnection` points Spring at the container.

> "I test against real Postgres with Testcontainers because the ledger's guarantees live in the database (constraints, triggers, transactions), and a fake DB can't prove those."

---

## Phase 1: double-entry bookkeeping

**The rule.** Every money movement is a *transaction* with two or more *entries*.
Total debits must equal total credits. Money is never created or destroyed, only moved.

**Debit and credit are sides, not plus and minus.** What a debit does depends on the
account type's *normal side*:

| Type | Normal side | Example in a payments app |
|---|---|---|
| Asset | Debit | The bank's cash at the settlement bank |
| Liability | Credit | A customer's wallet (money the bank *owes* the customer) |
| Income | Credit | Fees earned |
| Expense | Debit | Cashback paid out |
| Equity | Credit | Owner's capital |

Alice tops up ₹1,000: **debit** Cash (asset goes up), **credit** Alice's wallet
(liability goes up). Alice pays Bob ₹250 + ₹0.50 fee: debit Alice 250.50, credit Bob
250.00, credit Fees 0.50. Three lines, still balanced.

**Accounting equation.** Assets = Liabilities + Equity + (Income − Expenses). The
Phase 1 test checks it holds after a series of postings.

**Why not just a `balance` column?** A stored balance can drift from history (a bug, a
race, a manual fix). If balance is always `SUM(entries)`, the history *is* the truth and
any balance can be audited and recomputed for any point in time. (Later we may cache a
balance for speed, but it must always be derivable from entries.)

> "Balance is a derived value. The source of truth is an append-only list of balanced entries, so every rupee is traceable."

**Paise as `long`.** `double` can't represent 0.1 exactly, so sums drift. Integers in the
smallest unit are exact. `Math.addExact` throws on overflow instead of silently wrapping.
The DB column is `BIGINT` with `CHECK (amount_paise > 0)`; direction carries the sign.

**Append-only.** Postgres triggers reject `UPDATE`, `DELETE` and `TRUNCATE` on ledger
tables. To fix a mistake you post a *reversing* transaction (Phase 3), the same way an
accountant never erases a line in the books. This gives a free audit trail.

**Defence in depth.** The balance rule is checked twice:
1. In Java (`PostingRules`) for fast, friendly errors (HTTP 422).
2. In Postgres with a `DEFERRABLE INITIALLY DEFERRED` constraint trigger. "Deferred"
   means it runs at `COMMIT`, after all entries are in; checking each row as it is
   inserted would fail immediately, because one leg alone is never balanced.

The test `databaseRejectsUnbalancedTransactionEvenIfJavaIsBypassed` writes raw SQL to
prove the DB catches it even when Java is skipped.

---

## Transactions and `@Transactional`

A database transaction is **ACID**: Atomic (all or nothing), Consistent (constraints
hold at commit), Isolated (concurrent transactions don't see each other's half-done
work), Durable (once committed, survives a crash).

`@Transactional` on `JournalService.post` makes Spring wrap the bean in a **proxy**. The
proxy begins a transaction, calls your method, then commits, or rolls back if a
`RuntimeException` escapes. So the transaction header and all its entries are saved
together or not at all.

Gotchas interviewers love:
- **Self-invocation:** calling a `@Transactional` method from another method *in the same class* skips the proxy, so no transaction starts.
- **Checked exceptions don't roll back by default**, only unchecked ones (use `rollbackFor` if needed). That is why our exceptions extend `RuntimeException`.
- `readOnly = true` is a hint that lets the driver/DB optimize; it doesn't make reads magically consistent.
- Default isolation in Postgres is **READ COMMITTED**. Phase 2 will need locking (`SELECT ... FOR UPDATE`) to stop two concurrent transfers both passing an overdraft check.

---

## JPA vs JDBC: why this project uses `JdbcClient`

| | JPA / Hibernate | JDBC (`JdbcClient`) |
|---|---|---|
| You write | Entity classes; SQL is generated | SQL by hand |
| Strengths | Less boilerplate for CRUD-heavy apps, relationships, caching | Total control, predictable queries, easy to read |
| Risks | Hidden queries (N+1), *dirty checking* may issue `UPDATE`s you didn't write | More code |

A ledger is insert-heavy, relies on exact SQL (`SUM ... FILTER`, `FOR UPDATE`,
`RETURNING`) and must never update history. JPA's automatic dirty checking (change a
field on a managed entity and Hibernate writes an `UPDATE` at flush) works against an
append-only design. Plain SQL also plays to an existing strength in SQL.

> "I chose JDBC over JPA because the ledger is append-only and correctness-critical. I want every statement to be one I wrote and can reason about. For a CRUD admin panel, I'd happily use JPA."

---

## Java features you'll see

- **`record`**: immutable data class; compiler writes constructor, accessors (`id()`), `equals`, `hashCode`, `toString`. Good for DTOs and rows.
- **`enum` with fields**: `AccountType.ASSET.normalSide()`.
- **Text blocks** `"""..."""`: multi-line SQL/JSON strings.
- **`Optional`**: `findById` returns `Optional<Account>` instead of `null`; `.orElseThrow(...)` turns "missing" into a 404.
- **Lambdas / method refs**: `RowMapper` is a function `(ResultSet, rowNum) -> Account`.
- **Bean Validation**: `@NotBlank`, `@Positive` on request records + `@Valid` gives a 400 before your code runs.
- **`@RestControllerAdvice`**: one place maps exceptions to HTTP status codes (404, 409, 422) as RFC 9457 problem-details JSON.

---

## Phase 2: safe transfers

**The double-spend race.** Two requests both read balance 100, both see enough, both spend
100. Fix: `SELECT ... FOR UPDATE` on the account rows *before* reading the balance. The
second request waits, and under READ COMMITTED its next statement sees the first one's entries.

**Deadlocks.** A->B locks A then B; B->A locks B then A; each waits for the other forever.
Fix: always lock in the same order (`ORDER BY id`).

**Idempotency keys.** A client that times out cannot know whether the payment happened, so it
retries with the same key. The first statement inserts the key (`ON CONFLICT DO NOTHING`); a
concurrent duplicate waits on the primary key, then returns the original transfer. Same key with
a different body is a 422. The key commits with the money, so a failed transfer releases it.

**Scope.** In Phase 2 keys were global, and the raw `/ledger-transactions` API has no overdraft check.
Hardening 1 made that API admin-only; the hardening pass before the UI scoped keys per user (below).

> "I lock accounts in id order, then check the balance, then post. The idempotency key commits in the same transaction, so a retry can never move money twice."
---

## Phase 3: state machine, reversals, audit trail

**State machine.** New transfers are `COMPLETED`, or `PENDING` with a hold. `PENDING` becomes
`COMPLETED` or `FAILED`; `COMPLETED` can become `REVERSED`. Anything else is a 409. Repeating a
transition that already happened is a no-op, so clients can retry.

**Status is derived.** There is no status column to drift: status is the latest row in the
append-only `transfer_events`. A Postgres trigger rejects an event that does not continue from
the current status, and a CHECK rejects illegal transitions, even if Java is bypassed.

**Holds are ledger entries.** A hold moves money from the payer to an in-flight account, so it
cannot be spent twice. Completing moves it to the payee; failing moves it back.

**Reversals.** A reversal is a new opposite posting; nothing is edited. It is refused if the payee
no longer has the money.

**Lock, then read.** The status is read in a separate statement after `FOR UPDATE`. A single
statement would use a snapshot from before the wait and could see a stale status.

> "Status is the last event in an append-only log, and every event points at the ledger transaction that moved the money."

---

## Phase 4: transactional outbox

**The dual-write problem.** Saving to the database and publishing to a broker are two systems.
Publish first and the database may roll back (a false event); commit first and the app may crash
before publishing (a lost event).

**The outbox.** The event is a row in the `outbox` table, written in the *same transaction* as the
state change: both commit or neither does. A deferred Postgres trigger refuses a transfer event
with no outbox row, and `Propagation.MANDATORY` refuses to write one outside a transaction.

**At-least-once.** The relay publishes, *then* marks the row sent. A crash in between rolls back, so
the event is published again. Marking first would be at-most-once, and could lose events.

**Idempotent consumers.** Each consumer inserts `(consumer, event_id)` into `processed_events` in the
same transaction as its own work. A duplicate hits the primary key and is skipped. This makes the
*effect* happen once. It only covers work in that transaction: an email or HTTP call still needs an
idempotency key on the other side.

**Parallel publishers and order.** `FOR UPDATE SKIP LOCKED` lets publishers take different rows. In
Phase 4 an event waited while an earlier one for the same *transfer* was unsent; Hardening 4 widened
this to the same *account*, for Kafka's per-account streams.

**Retries.** A failed publish backs off (1s, 2s, 4s... about a minute) and never gives up. Watch for
old unsent rows with a growing `attempts` count.

**The crash test.** The tests terminate the publisher's Postgres connection mid-transaction, before
and after delivery. They check that the event is redelivered but processed once.

**Trade-offs.** The row lock is held while publishing, so a slow broker ties up a connection. Sent
rows are kept; a real system would archive them. Polling adds up to a second of delay.

**Kafka.** Added in Hardening 4: an `EventPublisher` that sends keyed by account and waits for the
ack. Consumers still deduplicate on the event id, because Kafka can redeliver too.

> "I write the event in the same transaction as the state change, publish at least once, and deduplicate in the consumer, so the effect happens exactly once."

---

## Phase 5: daily reconciliation

**Why.** Our ledger can be perfectly balanced and still disagree with the other bank. Reconciliation
compares two independent records of the same day and lists every difference. Here the other side is a
simulated CSV file, with errors injected on purpose.

**What is compared.** Transfers that became `COMPLETED` or `REVERSED` that day; amounts come from the
ledger entries. Holds, failures and raw postings such as top-ups do not settle, so they are left out.
Both sides share a *reference*, such as `T42-PAYMENT` or `T42-REVERSAL`.

**Exception types.**

| Type | Meaning | Possible cause |
|---|---|---|
| `MISSING_IN_FILE` | Only the ledger has it | Other bank never processed it, or a cut-off difference |
| `MISSING_IN_LEDGER` | Only the file has it | We lost it, or it belongs to another day |
| `AMOUNT_MISMATCH` | Both have it, amounts differ | Fee, currency or data error |
| `DUPLICATE_IN_FILE` | Extra line for one reference | File error, or a real double charge |

With duplicates, the line that agrees with the ledger is the match and the rest are exceptions. Every
ledger item and every file line ends up in the results: nothing is silently skipped.

**Safe to rerun.** A rerun deletes and rewrites the day's results in *one transaction*. Same inputs give
the same results; a corrected file clears its old exceptions; a rerun that fails rolls back and keeps
the previous result. Deleting is fine here because results are *derived*; the ledger is never touched.

**Lock, then read (again).** `pg_advisory_xact_lock` on the date makes runs of one day take turns. The
file and ledger are read after the lock, so a slow run cannot overwrite a newer result with old data.

**Trailer.** The last line holds the line count and total. Without it, a half-delivered file would look
like hundreds of missing transactions. A bad file is rejected whole.

**Cut-off.** A day is midnight to midnight in India. `created_at` is when the transaction *started*, so
one that starts at 23:59:59 belongs to that day even if it commits later. The job runs at 02:00, and a
rerun picks up anything late. Reconciling today is allowed but provisional.

**Exceptions are not auto-fixed.** A mismatch says the records differ, not who is right. A person
investigates and posts a correcting entry.

**Testing honestly.** The generator and the job share the query that reads the ledger, so a bug there
could cancel out. The mismatch tests therefore use hand-written files; the generator has its own test.

**Trade-offs.** Only the latest result per day is kept; the file's SHA-256 shows which file it came from.
Payer and payee are not compared, and a payment in the next day's file shows up as two exceptions. A
day is loaded into memory; large volumes would be compared in SQL from a staging table.

> "Reconciliation matches two independent records by reference, classifies every difference, and replaces a day's results atomically, so it can be rerun any time without duplicates."

---

## Hardening 1: login and authorization

**Authentication vs authorization.** Authentication is *who are you* (a valid token: otherwise **401**).
Authorization is *what may you do* (your account, your role: otherwise **403**).

**Passwords: BCrypt.** Only a hash is stored. BCrypt is deliberately slow (about 0.1s per check) and salts
every password, so a stolen `users` table is expensive to crack and identical passwords hash differently.
Login answers "invalid username or password" for both cases, and checks a dummy hash when the user doesn't
exist, so timing doesn't reveal which usernames are real.

**JWT.** `header.claims.signature`, each part base64. Anyone can *read* the claims (`sub` = user id,
`roles`, `exp`); only the holder of the HMAC secret can *sign* them. So every request is verified without a
database lookup. The cost: a token can't be revoked early, hence the 15-minute lifetime. The decoder pins
HS256 and checks the issuer, so `alg: none` or a token signed with another key is a 401.

**Spring Security's filter chain.** Filters run before any controller: the bearer-token filter validates
the JWT, then URL rules decide (`/ledger-transactions` needs `ROLE_ADMIN`). Rules that depend on *data*
("is this your account?") live in `AccessGuard`, called by controllers. Services stay security-free, so
jobs and tests can call them directly.

**Ownership can't drift.** The owner is checked before the transfer's transaction begins, which is only
safe because it never changes: a trigger refuses any update to `owner_user_id`.

**No secret in the repo.** The signing key comes from `LEDGER_JWT_SECRET`; without it the app refuses to
start rather than run with a guessable key. Tests use their own key in `src/test/resources/config/`.

> "Tokens prove who you are; roles and ownership decide what you may touch. Spending is allowed only from accounts you own, and the database won't let ownership change underneath that check."

---

## Hardening 2: hold expiry

**Problem.** A hold parks the payer's money in flight. If nobody completes or fails it, the money is stuck.

**Fix.** Each hold gets `hold_expires_at`. A `@Scheduled` job finds expired `PENDING` holds and fails them
with reason `hold expired`: a *new* ledger transaction refunds the payer and a *new* event records it. The
hold's original entries stay. Completing an expired hold is refused even before the job runs, so the
deadline doesn't depend on job timing.

**One release, many jobs.** The job's list may be stale; each hold is re-checked under its row lock in its
own transaction. Two app instances running the job at once release each hold exactly once.

**Testable time.** Code asks an injected `Clock` bean instead of `Instant.now()`. The test swaps in a
`MutableClock` (via `@Primary`) and moves it past the deadline: no sleeping, no flakiness.

**A bug the test caught.** Java's clock has nanosecond digits; Postgres keeps microseconds and *rounds*.
The stored deadline came out slightly later than the computed one, so a hold checked exactly at its
deadline looked unexpired. Deadlines are now truncated to microseconds before saving.

> "Expiry is just another state transition, written as new entries, so the audit trail shows exactly when and why the money came back."

---

## Hardening 3: proving lock order

**Claim.** Every path locks accounts in id order (transfers, completes, fails, reversals, expiry), so two
transactions can never each hold a lock the other needs.

**Proof.** Postgres detects real deadlocks (after `deadlock_timeout`, 1s) and aborts one transaction with
SQLSTATE `40P01`, which reaches Java as an exception. The test runs 32 threads of A→B against B→A, plus a
mix of every operation around a 3-account ring, and requires zero unexpected exceptions and exact balances.

**Does the test have teeth?** A control test locks in caller order and *does* see `40P01`. And a deliberate
mutation (lock payer, then payee) makes the main test fail with "deadlock detected".

> "A concurrency test is only convincing if you've seen it fail: I break the lock order on purpose and the test catches the deadlock."

---

## Hardening 4: Kafka publisher

**Partitions and keys.** A Kafka topic is split into partitions; order is guaranteed *within* a partition.
Records with the same key always go to the same partition. Each event is published once per wallet it
touches (payer and payee), keyed by account id, so each account's history is one ordered stream.

**Ack before "sent".** The producer uses `acks=all` (every in-sync replica has the record) and is
idempotent (its own retries can't duplicate or reorder). The relay marks the outbox row sent only after
both records are acknowledged. A timeout or error leaves it unsent for retry: at-least-once. A crash between
ack and "sent" publishes again, so consumers deduplicate on the `eventId` header.

**Per-account order needs per-account locks.** The relay holds back an event while an *older unsent* event
touches either of its accounts. That only matches real order if outbox ids follow commit order per account,
which is true because every transaction that writes an event holds both accounts' row locks (complete and
fail were changed to lock them too).

**Proof.** 16 writers and 3 publishers at once against real Kafka; every account's stream must contain
exactly its outbox events, never going backwards. Pausing the broker leaves rows unsent. Switching the
relay back to per-transfer ordering makes the test fail.

> "Keyed by account, acked before marked sent, deduplicated by event id: complete, ordered per account, at least once."

---

## Phase 6: packaging and proof

**Docker image, container, layer.** An *image* is a read-only filesystem snapshot plus a start command; a
*container* is a running instance of it. A Dockerfile builds the image step by step, and each step is a
cached *layer*: if a step's inputs haven't changed, Docker reuses it. That's why `pom.xml` is copied and
dependencies downloaded *before* the source code: editing Java doesn't re-download Maven Central.

**Multi-stage build.** Stage 1 (`eclipse-temurin:21-jdk`) has the compiler and Maven and builds the jar.
Stage 2 (`21-jre-alpine`) gets only the result. The shipped image has no compiler, no Maven, no sources:
smaller, and less for an attacker to use. Spring Boot's *layered* jar splits dependencies from our own
classes, so a code change re-ships only the small last layer.

**Non-root.** By default a container runs as root. Ours runs as uid 10001, `/app` is owned by root (the app
can't rewrite its own code), and only `/app/settlement-files` is writable.

**HEALTHCHECK.** Docker runs a command every 10s; here it asks `/actuator/health`, which is `UP` only when
the database answers. `docker ps` shows `healthy`, and Compose can wait for it. The entrypoint uses the
*exec form* (`["java", ...]`), so Java is PID 1 and receives `docker stop`'s SIGTERM for a graceful shutdown.

**Compose.** One file describes the app, Postgres and Kafka, their network (services reach each other by
name: `postgres:5432`, `kafka:9092`) and volumes (data that survives `down`; `down -v` deletes it).
`depends_on: condition: service_healthy` starts the app only once both dependencies pass their
healthchecks, not merely once their containers exist. `up --wait` returns when everything is healthy.

**Secrets.** Compose reads `.env` automatically and substitutes `${VARS}`. `.env` is gitignored and
`.dockerignore`d; `.env.example` documents what to set. `${VAR:?message}` refuses to start without a value,
so a missing JWT secret is an error, not an empty key.

**CI (GitHub Actions).** A *workflow* (YAML in `.github/workflows/`) runs *jobs* on GitHub's machines on
every push and pull request. `setup-java` installs JDK 21 and caches `~/.m2` keyed on `pom.xml`. The runner
has Docker, so Testcontainers works exactly as locally. Test reports are uploaded as an *artifact* even
when tests fail (`if: always()`), because that's when you need them. A second job proves the image builds.

**Load testing with k6.** Why k6 rather than Gatling: it runs from a Docker image with nothing to install
and nothing added to the Maven build; the script is plain JavaScript; and *thresholds* (p95 < 500 ms, 0%
errors) and *checks* make the run pass or fail on its own, like a test. Gatling is a fine choice for a
JVM-only team and its reports are richer; k6 was the smaller step here.

**Virtual users, throughput, percentiles.** A VU is a simulated client looping over a scenario.
*Throughput* is completed requests per second. *p95 latency* is the time 95% of requests beat: averages
hide the slow tail that users actually notice, percentiles show it.

**What the load test proves.** Not just speed: afterwards, the sum of all balances is unchanged, no
balance is negative, every transaction balances, no idempotency key moved money twice, and Kafka holds
every event. Contention is deliberate: one *hot* wallet that everyone pays (all lock one row), and shared
idempotency keys resent concurrently.

**What it found.** The API wrote about 600 transfers/s, but the outbox relay published about 99 events/s
(one per transaction, waiting for each ack), so under sustained load events reached Kafka about 6 minutes
late. Nothing was lost; it was a throughput limit, fixed below.

> "I package it as a non-root multi-stage image, run the full stack with healthchecks gating startup, prove every push in CI against real Postgres and Kafka, and load test it with assertions on the money, not just the latency."

---

## Publisher throughput: batching the relay

**Measure before fixing.** The relay took 9.9 ms per event. About half was `linger.ms`: since Kafka 4 the
producer waits up to 5 ms for more records before sending, hoping to fill a batch, and the relay was waiting
on every single send. The rest was one database transaction per event: a commit waits for the disk (about
6 ms on Docker Desktop). Setting `linger.ms=0` alone doubled the rate (100 → 201 events/s).

**Batching.** Fixed costs (a commit, a network round trip) are paid once per batch instead of once per
event. The relay claims up to `ledger.outbox.batch-size` rows (default 500) in id order with
`FOR UPDATE SKIP LOCKED`, hands every record to the producer without waiting, waits once for all acks,
then marks the delivered rows sent in **one** `UPDATE ... WHERE id = ANY(:ids)`, and commits.
`ledger.outbox.poll-interval` (default 1s) is how long it sleeps when the outbox is empty.

**Producer settings.**
- `acks=all`: the broker answers only when every in-sync replica has the record.
- `enable.idempotence=true`: the producer numbers its records per partition; the broker drops a repeat and
  rejects a gap, so the producer's own retries can't duplicate or reorder.
- `max.in.flight.requests.per.connection=5`: how many requests may be sent before the first is answered.
  More in flight is faster, but idempotence only guarantees order up to 5.
- `linger.ms=0`: send now. The relay already hands over a whole batch at once.

**Partial failure.** The batch isn't all-or-nothing. Each event is marked sent only if *all* its records
were acked. A failed event backs off for a retry. Later events in the batch that share an account with it
are left untouched, so they can't overtake it. Events for other accounts still go through.

**Why records for one account are chained.** The idempotent producer keeps order while it is retrying, but
once a send fails for good (say its delivery timeout expires) a later record for the same key can still
succeed. Our retry of the failed one would then land after it. So the relay sends an account's next record
only after the previous one is acked: a failure stops that account's later records from going out at all.
Different accounts are sent in parallel. The cost: one very hot account is a chain of round trips.

**Result** (same laptop, same 60 s k6 load). Before: 99 events/s, 34,150 events still queued when the
load stopped, events up to about 6 minutes late. After: the relay keeps up (backlog never above 600, zero
at the end), event lag p50 0.3 s, p95 1.0 s, max 1.6 s; draining a backlog runs at 517 events/s, held back
by the hot wallet, which is in 30% of events.

**Proof.** `KafkaBatchPublisherTest`, against real Kafka and Postgres, with a template that fails chosen
records: a failure mid-batch marks only acked events sent and nothing for that account reaches Kafka until
the retry; 16 writers, 3 relays and 5% random failures leave every account's stream complete and in order;
with no failures, each event arrives exactly once per account. The older `KafkaPublisherTest` is unchanged.

> "Batch per transaction, send all, wait once, one UPDATE; chain per key so a failure can't be overtaken."

---

## Before the UI: pagination and per-user keys

**Offset vs keyset pagination.** Offset paging is `ORDER BY id DESC LIMIT 50 OFFSET 500`: "skip 500 rows,
give me 50". Two problems. Postgres still reads and throws away the 500 skipped rows, so deep pages get
slower. And if a new entry arrives between two requests, every row shifts down by one: the next page repeats
a row you already saw (or, when rows go away, skips one). Keyset (cursor) paging remembers *where you were*
instead of *how many you skipped*: `WHERE id < :cursor ORDER BY id DESC LIMIT 50`, where the cursor is the
last id of the previous page. The `(account_id, id)` index jumps straight to the cursor, so page 1,000 costs
the same as page 1. New entries get higher ids, so they land above the first page and never shift later
pages. The cost: you can only move forward from a cursor (no "jump to page 37", no total page count),
which suits a statement you scroll through.

**How the API does it.** It asks Postgres for `limit + 1` rows. If the extra row exists, there is another
page, and `nextCursor` is the id of the last row returned; otherwise `nextCursor` is null. `limit` is
1 to 200 (default 50), so no single request can ask for a whole history. The id makes a strict order:
ids are unique, so no two entries tie (a timestamp could tie, and ties make cursors skip or repeat rows).

**Why idempotency keys are scoped to the user.** A key only means something to the client that made it:
"this is my request #42". With one global namespace, two unrelated users who both send `order-42` collide,
and the second gets the first one's error. Worse, the 422 "key already used for a different transfer"
told a caller that *someone* had used that key: an information leak. Now the key is unique on
`(user_id, key)` (migration V9). The same key from two users is two transfers. Reusing another user's
key is indistinguishable from using a fresh one. Your own retry still returns your original response.

**How the migration works without breaking append-only.** The claim table (`idempotency_keys`) gets
`user_id` and a `transfer_id` link; replays find the transfer through the claim. `transfers.idempotency_key`
just stops being unique, so the append-only `transfers` table isn't updated. Existing keys are scoped to
the payer wallet's owner. `user_id` NULL is an internal "no user" scope, kept unique with
`UNIQUE NULLS NOT DISTINCT` (Postgres normally treats every NULL as different from every other).

**Proof.** `StatementPaginationTest` pages through 500 entries, 37 at a time, while another thread keeps
writing to the same account: each entry is seen exactly once, newest first. `IdempotencyScopeTest`: two
users with the same key get two independent transfers; a user's own retry gets the original body back;
10 concurrent sends per user make exactly one transfer each.

> "Keyset pages from a cursor, so new rows can't shift them; keys belong to the user who sent them, so nobody can collide with or probe someone else's."

---

## Phase 7: risk engine (limits, cooling-off, kill switches)

**Pre-trade risk checks.** Trading systems check every order *before* it reaches the market (size limits,
exposure, "is this account allowed to trade?"), because once an order executes it can't be taken back.
Payments are the same: a transfer that went through can only be undone by a new reversing transfer, and
only if the money is still there. So every new transfer runs a list of rules first, and the first one that
says no stops it. Here, in order: `TRANSFERS_PAUSED`, `WALLET_FROZEN`, `MAX_AMOUNT`, `VELOCITY`,
`DAILY_LIMIT`, `NEW_PAYEE_CAP`. A refusal is a **422** with the rule as a stable `code` (clients switch on it,
the UI shows a plain heading) and a `detail` with the numbers, for people.

**Where the checks sit.** Inside the transfer's transaction, *after* both wallets are locked and *before*
the funds check and any ledger write:

```
claim key → lock wallets (id order) → wallet types → RISK → funds → ledger entries → transfer → event + outbox
```

After the lock, because the numbers a rule reads ("spent today") must not change between reading them and
writing the transfer; that is the check-then-act race again (see Phase 2). Before the funds check, so a frozen
wallet is told it is frozen, not that it is short of money. A replay of a transfer that already succeeded is
never re-checked: no money moves, so it still gets its answer even while transfers are paused.

**Recording a refusal that rolled back.** The refusal must be stored (`risk_decisions`: who, what, which
rule, why, when), but the refused transfer's transaction rolls back, and anything written inside it goes too.
Two ways out:

- A nested `REQUIRES_NEW` transaction, written while the wallet locks are still held. It needs a *second*
  database connection per request. Under load, every pooled connection can be held by a request that is
  waiting for one more: the pool deadlocks.
- Write it *after* the rollback, in a short transaction of its own (what this project does). One connection
  at a time, no locks held.

To run code after the rollback, `transfer()` opens its transaction by hand with **`TransactionTemplate`**
instead of `@Transactional`: `tx.execute(...)` commits or rolls back when the lambda ends, and the
`catch` after it runs with the transaction already gone. Why not just call another `@Transactional` method
of the same class? Spring's transactions work through a *proxy* wrapped around the bean; a call from inside
the class (`this.record(...)`) never passes through the proxy, so the annotation silently does nothing.
`TransactionTemplate` has no such trap.

**Why limits are computed from the ledger, not kept in a counter.** The obvious design is a `spent_today`
column: add to it on every transfer, reset it at midnight. Every way that counter can go wrong is a real bug
in real systems:

- it is updated in a different place than the money, so a crash or rollback between the two leaves them
  disagreeing (counted but not sent, or sent but not counted)
- retries double-count unless the counter is itself idempotent
- the midnight reset is one more job that can fail, run late, or run twice
- once it is wrong, nothing tells you: there is no second source to compare it with

The ledger already records every paisa that left the wallet, append-only, in the same transaction as the
money. So "spent today" is a query: `SUM(amount_paise)` of the wallet's DEBIT entries since midnight in India.
It can't drift, because there is nothing separate to drift. Midnight needs no job: tomorrow's query simply
starts at tomorrow's midnight. It is cheap because a partial index (V12) holds just debit rows by
`(account_id, created_at)` with the amount included, so the sum reads only today's debits for one wallet.
The same idea gives velocity (the wallet's latest N transfers: if all N are inside the window, it has used up
its rate) and cooling-off (when this wallet first paid that payee, and how much since), from `transfers`.

**What it costs, and keeping it small.** The rules run under the payer's lock, and every other transfer from
that wallet waits for it, so time spent there is paid by everyone in the queue. The first version read the
rules' inputs with six separate queries: six round trips inside the critical section, and 15% less throughput
in the load test. All six are now one SQL statement of scalar subqueries (`RiskRepository.inputs`), each a
short indexed read; the payee total sits in a `CASE` branch, so Postgres only sums it while the cooling-off
window is open. That brought the cost to about 10%, the price of one more statement and two more index
entries per transfer ([numbers](../loadtest/RESULTS.md#phase-7-the-cost-of-the-risk-checks)).

**Gross, not net: the trade-off.** "Spent today" counts *every* debit: a hold that later failed and was
refunded still counts, and so does a reversal out of a wallet (a payee giving money back) and a back-office
withdrawal. The refund or reversal does **not** free up the limit. The alternative is to net them out (count
only transfer debits, minus failed-hold refunds and reversals back to the payer). That is friendlier, but
more rules to get right, and it lets someone cycle money (hold, cancel, hold again) past what the limit
meant to allow. Gross outflow is the conservative reading and needs no interpretation of what caused a debit.

**Concurrency: why two transfers can't both slip under the limit.** Both transfers lock the payer's row
first. The second waits; when it gets the lock, its next statement (under READ COMMITTED, each statement sees
what has committed) sees the first one's debit. `RiskConcurrencyTest` pins down that exact interleaving
(a transfer blocked on the lock, the debit committed while it waits, the transfer refused), then races 2 and
8 threads for many rounds. Moving the check before the lock makes three of its tests fail.

**Cooling-off for new payees.** Most fraud in instant payments isn't a stolen password; it is a person talked
into paying a scammer ("your account is compromised, move your money to this safe account"). The payee is
almost always new. So for 24 hours after a wallet first pays someone, the total it may send them is capped
(₹5,000 by default); banks do the same when you add a new beneficiary. A scammer has a small window and a small
amount; a genuine payee is unaffected after a day. The window opens with the first transfer that *went
through*; a refused attempt starts nothing.

**Kill switches in real payment systems.** Every serious payment system can stop money moving, fast,
without a deploy: freeze one account (account takeover, a court order, a fraud investigation) or pause a whole
flow (a bug paying people twice, a partner bank down, an attack in progress). Trading venues are required to
have them for the same reason: when something is going wrong at machine speed, the first job is to stop it,
then investigate. What makes one trustworthy:

- **Stored, not in memory.** The state is in Postgres, so every app instance sees it and a restart can't
  forget it (`KillSwitchTest` boots a second copy of the app on the same database to prove it).
- **Audited.** Each change is a new row with the admin's id (from their token) and a required reason.
  Like transfer status, the current state *is* the latest row, so the audit trail can't disagree with it.
- **Exact where it matters.** A freeze takes the wallet's own row lock, the same lock transfers take: a
  transfer in progress finishes first, and every transfer after the freeze commits sees it. The global pause
  is read without a lock (locking one row on every transfer would make it the busiest row in the database),
  so a transfer already past its check when the pause commits still completes.
- **Narrow.** Freezing blocks money *leaving*; money can still arrive. Admins can still settle a frozen
  wallet's existing holds.
- **Quiet to the customer.** The customer sees "this wallet is frozen, contact support"; the admin's reason
  (which may name a fraud case) stays internal.

**One clock for business time.** The rules compare the clock's "now" with `ledger_entries.created_at` and
`transfers.created_at`. Those used to come from Postgres `now()`; tests move the injected `Clock` by hours,
so "today" and "24 h after the first transfer" would have been measured against two different clocks. Rows are
now stamped by the injected clock (the system clock in production), truncated to microseconds as Postgres
stores them. Truncation mattered again: with nanoseconds, the driver rounded a window bound up by a fraction
of a microsecond, and a transfer fell out of its own velocity window.

**Proof.** `RiskRefusalTest` (422 + code, no ledger rows, recorded, key reusable, rule order),
`DailyLimitTest` (at the limit / one paisa over, holds, reversals, back-office debits, reset at the exact
India midnight), `VelocityTest` (sliding window to the microsecond), `CoolingOffTest` (refused 1 µs before
24 h, lifted at 24 h), `KillSwitchTest` (freeze, pause, audit, restart), `RiskConcurrencyTest`,
`RiskAdminAuthTest` (401/403 on every admin endpoint, and nothing changes).

> "Limits are a query over the append-only ledger, run under the same lock as the transfer, so they can't drift and two transfers can't race past them; kill switches are audited rows in the database, so every instance agrees and a restart can't forget."
