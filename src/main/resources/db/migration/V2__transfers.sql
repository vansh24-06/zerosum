-- =====================================================================
-- Phase 2: safe transfers
--
--  idempotency_keys  a key is "claimed" by inserting it; the primary key makes
--                    the claim race-free
--  transfers         one row per successful wallet-to-wallet transfer, linked
--                    to the ledger transaction that moved the money
--
-- The claim, the ledger rows and the transfer row commit (or roll back) together.
-- So a FAILED transfer releases its key and the client may retry with it.
-- =====================================================================

CREATE TABLE idempotency_keys (
    key         TEXT        PRIMARY KEY CHECK (length(key) BETWEEN 1 AND 255),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE transfers (
    id                     BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    idempotency_key        TEXT        NOT NULL UNIQUE REFERENCES idempotency_keys (key),
    from_account_id        BIGINT      NOT NULL REFERENCES accounts (id),
    to_account_id          BIGINT      NOT NULL REFERENCES accounts (id),
    amount_paise           BIGINT      NOT NULL CHECK (amount_paise > 0),
    description            TEXT        NOT NULL,
    ledger_transaction_id  BIGINT      NOT NULL UNIQUE REFERENCES ledger_transactions (id),
    created_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK (from_account_id <> to_account_id)
);
