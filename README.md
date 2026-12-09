# Zerosum

[![CI](https://github.com/vansh24-06/zerosum/actions/workflows/ci.yml/badge.svg)](https://github.com/vansh24-06/zerosum/actions/workflows/ci.yml)

A double-entry payments ledger (a mini UPI-style backend) built with Java 21, Spring Boot 4 and PostgreSQL 16.
The name is its core rule: in every transaction, debits minus credits sum to zero, and Postgres refuses any that don't.

- **Exact money:** integer paise, never floating point
- **Append-only:** balances are the sum of entries; Postgres rejects edits and unbalanced postings
- **Safe transfers:** idempotency keys, account locks and overdraft checks
- **Lifecycle:** hold, complete, fail or reverse, with an audit trail
- **Events:** transactional outbox, at-least-once delivery, duplicate-safe consumers
- **Reconciliation:** daily check against a settlement file; mismatches become exceptions

## Run

Needs JDK 21 and Docker.

```bash
./mvnw test                   # all tests, on a throwaway Postgres
./mvnw spring-boot:test-run   # the app on localhost:8080, with its own Postgres
```

## API

| Method | Path | Purpose |
|---|---|---|
| POST | `/accounts` | Open an account |
| GET | `/accounts/{id}` | Account details |
| GET | `/accounts/{id}/balance` | Balance |
| GET | `/accounts/{id}/entries` | Statement |
| POST | `/ledger-transactions` | Raw balanced posting (trusted, no overdraft check) |
| POST | `/transfers` | Transfer; needs `Idempotency-Key`; `"hold": true` starts it as pending |
| POST | `/transfers/{id}/complete` | Pay out a held transfer |
| POST | `/transfers/{id}/fail` | Refund a held transfer |
| POST | `/transfers/{id}/reverse` | Reverse a completed transfer |
| GET | `/transfers/{id}` | Transfer details and status |
| GET | `/transfers/{id}/events` | Audit trail |
| POST | `/reconciliations/{date}/simulated-file` | Write a fake settlement file, with chosen errors |
| POST | `/reconciliations/{date}` | Reconcile a day; safe to rerun |
| GET | `/reconciliations/{date}` | Matches and exceptions |
| GET | `/actuator/health` | Health check |

A learning project: there is no authentication, so don't expose it publicly.
Design notes are in [docs/CONCEPTS.md](docs/CONCEPTS.md).

## Roadmap

- [x] 0-1. Setup and double-entry ledger
- [x] 2. Safe transfers
- [x] 3. Transfer state machine, reversals, audit trail
- [x] 4. Transactional outbox → events (in-app publisher; Kafka optional later)
- [x] 5. Daily reconciliation against a simulated settlement file
- [ ] 6. Docker Compose, CI, load test
- [ ] 7. Payment kill switch / cooling-off risk engine
