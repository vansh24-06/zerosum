-- =====================================================================
-- Phase 4: transactional outbox
--
--  outbox            one row per transfer event, written in the SAME transaction
--  processed_events  consumer side: which consumer already handled which event
--  notifications     what the example consumer produces
--
-- Transfer events from before this migration are not published.
-- =====================================================================

CREATE TABLE outbox (
    id                 BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id           UUID        NOT NULL UNIQUE DEFAULT gen_random_uuid(),
    transfer_event_id  BIGINT      NOT NULL UNIQUE REFERENCES transfer_events (id),
    transfer_id        BIGINT      NOT NULL REFERENCES transfers (id),
    event_type         TEXT        NOT NULL,
    payload            TEXT        NOT NULL,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    attempts           INT         NOT NULL DEFAULT 0,
    next_attempt_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_error         TEXT,
    sent_at            TIMESTAMPTZ
);
CREATE INDEX idx_outbox_unsent          ON outbox (id)              WHERE sent_at IS NULL;
CREATE INDEX idx_outbox_unsent_transfer ON outbox (transfer_id, id) WHERE sent_at IS NULL;

-- A transfer event cannot commit without its outbox row, even if Java forgets it.
CREATE FUNCTION check_event_in_outbox() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM outbox WHERE transfer_event_id = NEW.id) THEN
        RAISE EXCEPTION 'transfer event % has no outbox row', NEW.id USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER transfer_events_in_outbox
    AFTER INSERT ON transfer_events
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_event_in_outbox();

-- No foreign keys to the outbox below: a consumer could live in another service and database.
CREATE TABLE processed_events (
    consumer      TEXT        NOT NULL,
    event_id      UUID        NOT NULL,
    processed_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (consumer, event_id)
);

-- Deliberately no unique constraint on event_id: only processed_events prevents duplicates.
CREATE TABLE notifications (
    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id     UUID        NOT NULL,
    transfer_id  BIGINT      NOT NULL,
    message      TEXT        NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);
