-- =====================================================================
-- Hardening: per-account event order
--
-- Events go to Kafka keyed by account, so each account's history is one
-- ordered stream. The relay must therefore hold back an event while an
-- OLDER unsent event touches either of its accounts (before, it only held
-- back by transfer). These columns make that check a cheap index lookup.
--
-- Outbox id order is commit order per account because every transaction
-- that writes an event holds both accounts' row locks while it does.
-- =====================================================================

ALTER TABLE outbox ADD COLUMN from_account_id BIGINT, ADD COLUMN to_account_id BIGINT;

UPDATE outbox
   SET from_account_id = (payload::jsonb ->> 'fromAccountId')::bigint,
       to_account_id   = (payload::jsonb ->> 'toAccountId')::bigint;

ALTER TABLE outbox ALTER COLUMN from_account_id SET NOT NULL,
                   ALTER COLUMN to_account_id   SET NOT NULL;

DROP INDEX idx_outbox_unsent_transfer;
CREATE INDEX idx_outbox_unsent_from ON outbox (from_account_id, id) WHERE sent_at IS NULL;
CREATE INDEX idx_outbox_unsent_to   ON outbox (to_account_id, id)   WHERE sent_at IS NULL;
