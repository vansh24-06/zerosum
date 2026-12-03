-- =====================================================================
-- Phase 3: transfer state machine + audit trail
--
--   (new) -> COMPLETED -> REVERSED      one-step transfer
--   (new) -> PENDING -> COMPLETED       hold, then pay out
--            PENDING -> FAILED          hold, then refund
--
-- There is no status column. Status = the latest event, so the audit trail
-- and the current state cannot disagree. Every event points at the ledger
-- transaction that moved the money.
-- =====================================================================

-- Held money sits here between PENDING and COMPLETED / FAILED.
INSERT INTO accounts (code, name, type)
VALUES ('system:transfers-in-flight', 'Transfers in flight', 'LIABILITY');

CREATE TABLE transfer_events (
    id                     BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    transfer_id            BIGINT      NOT NULL REFERENCES transfers (id),
    from_status            TEXT,
    to_status              TEXT        NOT NULL,
    reason                 TEXT        NOT NULL,
    ledger_transaction_id  BIGINT      NOT NULL UNIQUE REFERENCES ledger_transactions (id),
    created_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- IS TRUE matters: a CHECK that evaluates to NULL would pass.
    CONSTRAINT legal_transition CHECK ((
        (from_status IS NULL AND to_status IN ('PENDING', 'COMPLETED'))
        OR (from_status = 'PENDING' AND to_status IN ('COMPLETED', 'FAILED'))
        OR (from_status = 'COMPLETED' AND to_status = 'REVERSED')
    ) IS TRUE)
);
CREATE INDEX idx_transfer_events_transfer ON transfer_events (transfer_id, id);

-- Phase 2 transfers were all one-step and successful.
INSERT INTO transfer_events (transfer_id, from_status, to_status, reason, ledger_transaction_id, created_at)
SELECT id, NULL, 'COMPLETED', 'created', ledger_transaction_id, created_at FROM transfers ORDER BY id;

-- Run the backfill's foreign key checks now, so the triggers below can be created.
SET CONSTRAINTS ALL IMMEDIATE;

-- An event must continue from the transfer's real current status.
CREATE FUNCTION check_transfer_transition() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    current_status TEXT;
BEGIN
    PERFORM 1 FROM transfers WHERE id = NEW.transfer_id FOR UPDATE;
    SELECT to_status INTO current_status FROM transfer_events
     WHERE transfer_id = NEW.transfer_id ORDER BY id DESC LIMIT 1;
    IF NEW.from_status IS DISTINCT FROM current_status THEN
        RAISE EXCEPTION 'transfer % is %, not %', NEW.transfer_id, current_status, NEW.from_status
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER transfer_events_transition
    BEFORE INSERT ON transfer_events
    FOR EACH ROW EXECUTE FUNCTION check_transfer_transition();

-- A transfer without any event would have no status: refuse it at COMMIT.
CREATE FUNCTION check_transfer_has_event() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM transfer_events WHERE transfer_id = NEW.id) THEN
        RAISE EXCEPTION 'transfer % has no event', NEW.id USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER transfers_have_event
    AFTER INSERT ON transfers
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_transfer_has_event();

-- Transfers and their audit trail are append-only, like the ledger.
CREATE TRIGGER transfers_append_only BEFORE UPDATE OR DELETE ON transfers
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_mutation();
CREATE TRIGGER transfers_no_truncate BEFORE TRUNCATE ON transfers
    FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_mutation();
CREATE TRIGGER transfer_events_append_only BEFORE UPDATE OR DELETE ON transfer_events
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_mutation();
CREATE TRIGGER transfer_events_no_truncate BEFORE TRUNCATE ON transfer_events
    FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_mutation();
