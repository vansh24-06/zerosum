-- =====================================================================
-- Phase 1: double-entry ledger schema
--
--  accounts             one row per account (a user's wallet, the bank's cash, fees...)
--  ledger_transactions  one row per business event ("Alice paid Bob 250.00")
--  ledger_entries       2+ rows per transaction; each moves money on ONE account
--
-- Invariants enforced by the DATABASE (not just Java), so no bug or manual
-- SQL session can break them:
--   1. amounts are positive integers in paise (BIGINT, CHECK > 0)
--   2. every transaction balances: sum(debits) = sum(credits), checked at COMMIT
--   3. ledger rows are append-only: UPDATE / DELETE / TRUNCATE raise an error
-- A balance is never stored; it is always SUM(entries).
-- =====================================================================

CREATE TABLE accounts (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    code        TEXT        NOT NULL UNIQUE,          -- business key, e.g. 'wallet:alice'
    name        TEXT        NOT NULL,
    type        TEXT        NOT NULL CHECK (type IN ('ASSET', 'LIABILITY', 'EQUITY', 'INCOME', 'EXPENSE')),
    currency    CHAR(3)     NOT NULL DEFAULT 'INR' CHECK (currency = 'INR'),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE ledger_transactions (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    description TEXT        NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE ledger_entries (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    transaction_id  BIGINT      NOT NULL REFERENCES ledger_transactions (id),
    account_id      BIGINT      NOT NULL REFERENCES accounts (id),
    direction       TEXT        NOT NULL CHECK (direction IN ('DEBIT', 'CREDIT')),
    amount_paise    BIGINT      NOT NULL CHECK (amount_paise > 0),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Balance queries filter by account; statement queries also order by id.
CREATE INDEX idx_ledger_entries_account ON ledger_entries (account_id, id);
CREATE INDEX idx_ledger_entries_txn     ON ledger_entries (transaction_id);

-- ---------------------------------------------------------------------
-- Invariant 3: append-only. Corrections are made by posting a NEW
-- reversing transaction (Phase 3), never by editing history.
-- ---------------------------------------------------------------------
CREATE FUNCTION reject_ledger_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'ledger is append-only: % on % is not allowed', TG_OP, TG_TABLE_NAME
        USING ERRCODE = 'restrict_violation';
END;
$$;

CREATE TRIGGER ledger_entries_append_only
    BEFORE UPDATE OR DELETE ON ledger_entries
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_mutation();
CREATE TRIGGER ledger_entries_no_truncate
    BEFORE TRUNCATE ON ledger_entries
    FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_mutation();

CREATE TRIGGER ledger_transactions_append_only
    BEFORE UPDATE OR DELETE ON ledger_transactions
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_mutation();
CREATE TRIGGER ledger_transactions_no_truncate
    BEFORE TRUNCATE ON ledger_transactions
    FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_mutation();

-- ---------------------------------------------------------------------
-- Invariant 2: every transaction balances.
-- A DEFERRED constraint trigger runs at COMMIT, after all entries of the
-- transaction have been inserted (checking row-by-row would fail on the
-- very first entry, since one leg alone is never balanced).
-- ---------------------------------------------------------------------
CREATE FUNCTION check_transaction_balanced() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    debits  BIGINT;
    credits BIGINT;
    n       INT;
BEGIN
    SELECT COALESCE(SUM(amount_paise) FILTER (WHERE direction = 'DEBIT'), 0),
           COALESCE(SUM(amount_paise) FILTER (WHERE direction = 'CREDIT'), 0),
           COUNT(*)
      INTO debits, credits, n
      FROM ledger_entries
     WHERE transaction_id = NEW.transaction_id;

    IF n < 2 OR debits <> credits THEN
        RAISE EXCEPTION 'ledger transaction % is unbalanced: debits=% credits=% entries=%',
            NEW.transaction_id, debits, credits, n
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER ledger_entries_balanced
    AFTER INSERT ON ledger_entries
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_transaction_balanced();
