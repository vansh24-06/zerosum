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

**Scope.** Keys are global (there is no login yet), and the raw `/ledger-transactions` API is
trusted: it has no overdraft check. Both need access control before real use.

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

**Parallel publishers and order.** `FOR UPDATE SKIP LOCKED` lets publishers take different rows. An
event waits while an earlier one for the same transfer is unsent, so order holds per transfer,
not across transfers. One stuck event blocks only its own transfer.

**Retries.** A failed publish backs off (1s, 2s, 4s... about a minute) and never gives up. Watch for
old unsent rows with a growing `attempts` count.

**The crash test.** The tests terminate the publisher's Postgres connection mid-transaction, before
and after delivery. They check that the event is redelivered but processed once.

**Trade-offs.** The row lock is held while publishing, so a slow broker ties up a connection. Sent
rows are kept; a real system would archive them. Polling adds up to a second of delay.

**Kafka later.** Add an `EventPublisher` that sends with the transfer id as the key and waits for the
ack. The consumer keeps the same `processed_events` check, because Kafka can redeliver too.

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
