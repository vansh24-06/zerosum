# Ledger: a double-entry payments ledger ("mini UPI backend")

Java 21 · Spring Boot 4 · PostgreSQL 16 · Flyway · JUnit 5 + Testcontainers

Money is stored as integer **paise**, the ledger is **append-only**, and every
balance is **computed from entries** (never stored). Each phase ends with a test
that proves it.

## Run it

Prerequisites: JDK 21 and Docker. Maven comes with the wrapper (`./mvnw`).

```bash
./mvnw test                 # all tests; spins up a throwaway Postgres in Docker

# Option A: app + a Testcontainers Postgres, zero setup
./mvnw spring-boot:test-run

# Option B: app against the Compose Postgres
docker compose up -d
./mvnw spring-boot:run
```

## Try the API

```bash
curl -XPOST localhost:8080/accounts -H 'content-type: application/json' \
  -d '{"code":"bank:cash","name":"Settlement cash","type":"ASSET"}'          # id 1
curl -XPOST localhost:8080/accounts -H 'content-type: application/json' \
  -d '{"code":"wallet:alice","name":"Alice","type":"LIABILITY"}'             # id 2

# Alice tops up ₹1,000.00
curl -XPOST localhost:8080/ledger-transactions -H 'content-type: application/json' -d '{
  "description": "Alice top-up",
  "lines": [{"accountId":1,"direction":"DEBIT","amountPaise":100000},
            {"accountId":2,"direction":"CREDIT","amountPaise":100000}]}'

curl localhost:8080/accounts/2/balance   # {"balancePaise":100000,"display":"₹1000.00",...}
curl localhost:8080/accounts/2/entries
```

| Method | Path | What it does |
|---|---|---|
| POST | `/accounts` | Open an account (`ASSET`, `LIABILITY`, `EQUITY`, `INCOME`, `EXPENSE`) |
| GET | `/accounts/{id}` | Account details |
| GET | `/accounts/{id}/balance` | Balance = sum of entries, in paise |
| GET | `/accounts/{id}/entries` | Account statement |
| POST | `/ledger-transactions` | Post a balanced set of debit/credit lines |
| POST | `/transfers` | Wallet-to-wallet transfer; needs an `Idempotency-Key` header |
| GET | `/transfers/{id}` | Transfer details |
| GET | `/actuator/health` | Health check |

## Layout

```
src/main/java/com/minipay/ledger/
  account/   Account record, repository (SQL), service, REST controller
  journal/   PostingRules (pure double-entry checks), JournalService (@Transactional posting)
  transfer/  TransferService: idempotency key, account locks, overdraft check
  common/    enums, Paise formatting, exception -> HTTP mapping
src/main/resources/db/migration/   Flyway SQL (schema + DB-level invariants)
src/test/java/...                  Phase0SmokeTest, Phase1LedgerTest, PostingRulesTest, LedgerApiTest
docs/CONCEPTS.md                   Interview notes for each concept used
```

## Phases

- [x] 0. Setup: Spring Boot, Postgres in Docker, Testcontainers smoke test (`Phase0SmokeTest`)
- [x] 1. Double-entry ledger: accounts, entries, balance = sum (`Phase1LedgerTest`)
- [x] 2. Safe transfers: atomic writes, overdraft check, idempotency keys, account locking (`Phase2TransferTest`)
- [ ] 3. Transfer state machine, reversals, audit trail
- [ ] 4. Transactional outbox → events
- [ ] 5. Daily reconciliation against a simulated settlement file
- [ ] 6. Docker Compose, CI, load test
- [ ] 7. Payment kill switch / cooling-off risk engine
