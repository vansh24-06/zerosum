-- =====================================================================
-- Phase 7: risk engine, part 4: kill switches
--
--  wallet_freeze_events    freeze / unfreeze one wallet: nothing may leave a
--                          frozen wallet (money may still come in)
--  transfer_switch_events  pause / resume ALL transfers
--
-- Like transfer status (V3), the current state is the LATEST event; there
-- is no flag column to update. So every change is kept, with the admin who
-- made it and why: the audit trail and the state can't disagree, and both
-- survive a restart because they live in the database. No event at all
-- means "not frozen" / "running".
-- =====================================================================

CREATE TABLE wallet_freeze_events (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    account_id     BIGINT      NOT NULL REFERENCES accounts (id),
    frozen         BOOLEAN     NOT NULL,
    admin_user_id  BIGINT      NOT NULL REFERENCES users (id),
    reason         TEXT        NOT NULL CHECK (length(reason) BETWEEN 1 AND 200),
    created_at     TIMESTAMPTZ NOT NULL
);
-- "Latest event for this wallet": one index row, read on every transfer.
CREATE INDEX idx_wallet_freeze_events_account ON wallet_freeze_events (account_id, id);

CREATE TABLE transfer_switch_events (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    paused         BOOLEAN     NOT NULL,
    admin_user_id  BIGINT      NOT NULL REFERENCES users (id),
    reason         TEXT        NOT NULL CHECK (length(reason) BETWEEN 1 AND 200),
    created_at     TIMESTAMPTZ NOT NULL
);

CREATE TRIGGER wallet_freeze_events_append_only BEFORE UPDATE OR DELETE ON wallet_freeze_events
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_mutation();
CREATE TRIGGER wallet_freeze_events_no_truncate BEFORE TRUNCATE ON wallet_freeze_events
    FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_mutation();
CREATE TRIGGER transfer_switch_events_append_only BEFORE UPDATE OR DELETE ON transfer_switch_events
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_mutation();
CREATE TRIGGER transfer_switch_events_no_truncate BEFORE TRUNCATE ON transfer_switch_events
    FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_mutation();
