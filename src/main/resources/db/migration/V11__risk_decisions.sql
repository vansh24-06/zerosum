-- =====================================================================
-- Phase 7: risk engine, part 1: the record of refusals
--
-- Every transfer passes pre-transfer risk checks (limits, freezes, pauses)
-- after its wallets are locked and before anything touches the ledger. A
-- refused transfer writes no ledger rows; it writes one row here instead:
-- who asked, what they asked for, which rule said no and why.
--
-- The refused transfer's own transaction rolls back, so this row is written
-- AFTER that rollback, in a short transaction of its own (see TransferService).
--
-- Append-only, like the ledger: a decision is a fact about the past.
-- =====================================================================

CREATE TABLE risk_decisions (
    id               BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id          BIGINT      REFERENCES users (id),          -- NULL: an internal (no-user) caller
    from_account_id  BIGINT      NOT NULL REFERENCES accounts (id),
    to_account_id    BIGINT      NOT NULL REFERENCES accounts (id),
    amount_paise     BIGINT      NOT NULL CHECK (amount_paise > 0),
    idempotency_key  TEXT        NOT NULL,
    rule             TEXT        NOT NULL CHECK (rule IN ('TRANSFERS_PAUSED', 'WALLET_FROZEN', 'MAX_AMOUNT',
                                                          'VELOCITY', 'DAILY_LIMIT', 'NEW_PAYEE_CAP')),
    reason           TEXT        NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL
);

CREATE TRIGGER risk_decisions_append_only BEFORE UPDATE OR DELETE ON risk_decisions
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_mutation();
CREATE TRIGGER risk_decisions_no_truncate BEFORE TRUNCATE ON risk_decisions
    FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_mutation();
