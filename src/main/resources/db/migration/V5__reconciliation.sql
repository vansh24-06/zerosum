-- =====================================================================
-- Phase 5: daily reconciliation
--
--  reconciliation_runs        one row per business date (Asia/Kolkata)
--  reconciliation_matches     settlements on which the ledger and the file agree
--  reconciliation_exceptions  everything else, for a human to investigate
--
-- These rows are derived, not history: a rerun replaces its day in one
-- transaction. The ledger itself is only read.
-- =====================================================================

CREATE TABLE reconciliation_runs (
    business_date  DATE        PRIMARY KEY,
    file_name      TEXT        NOT NULL,
    file_sha256    TEXT        NOT NULL,
    ledger_count   INT         NOT NULL,
    file_count     INT         NOT NULL,
    run_count      INT         NOT NULL DEFAULT 1,
    last_run_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE reconciliation_matches (
    id                 BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    business_date      DATE   NOT NULL REFERENCES reconciliation_runs (business_date),
    reference          TEXT   NOT NULL,
    transfer_event_id  BIGINT NOT NULL UNIQUE REFERENCES transfer_events (id),
    file_line          INT    NOT NULL,
    amount_paise       BIGINT NOT NULL CHECK (amount_paise > 0),
    UNIQUE (business_date, reference),
    UNIQUE (business_date, file_line)
);

CREATE TABLE reconciliation_exceptions (
    id                   BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    business_date        DATE   NOT NULL REFERENCES reconciliation_runs (business_date),
    type                 TEXT   NOT NULL,
    reference            TEXT   NOT NULL,
    transfer_event_id    BIGINT REFERENCES transfer_events (id),
    file_line            INT,
    ledger_amount_paise  BIGINT,
    file_amount_paise    BIGINT,
    UNIQUE (business_date, file_line),
    CONSTRAINT ledger_side_complete CHECK ((transfer_event_id IS NULL) = (ledger_amount_paise IS NULL)),
    CONSTRAINT file_side_complete   CHECK ((file_line IS NULL) = (file_amount_paise IS NULL)),
    -- IS TRUE matters: a CHECK that evaluates to NULL would pass.
    CONSTRAINT sides_fit_type CHECK ((
        (type = 'MISSING_IN_FILE' AND ledger_amount_paise IS NOT NULL AND file_amount_paise IS NULL)
        OR (type = 'MISSING_IN_LEDGER' AND ledger_amount_paise IS NULL AND file_amount_paise IS NOT NULL)
        OR (type = 'AMOUNT_MISMATCH' AND ledger_amount_paise <> file_amount_paise)
        OR (type = 'DUPLICATE_IN_FILE' AND file_amount_paise IS NOT NULL)
    ) IS TRUE)
);
-- A reference may have many duplicate lines, but only one other exception.
CREATE UNIQUE INDEX idx_reconciliation_exceptions_reference
    ON reconciliation_exceptions (business_date, reference) WHERE type <> 'DUPLICATE_IN_FILE';

-- Reconciliation selects settled events by day.
CREATE INDEX idx_transfer_events_settled ON transfer_events (created_at)
    WHERE to_status IN ('COMPLETED', 'REVERSED');
