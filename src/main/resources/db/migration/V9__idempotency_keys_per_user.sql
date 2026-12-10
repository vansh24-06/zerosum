-- =====================================================================
-- Idempotency keys are scoped to the user who sends them.
--
-- Before: a key was unique across ALL users. Another user's key got a 422,
-- which told the caller that key exists (and a client that picks keys like
-- "order-42" would collide with strangers). Now the claim is unique on
-- (user_id, key): the same key from two users is two separate transfers.
--
-- user_id NULL is the "no user" scope, for internal callers (back office,
-- tests). NULLS NOT DISTINCT makes NULL count as one value, so keys in that
-- scope are still unique (Postgres 15+).
--
-- The claim row now points at the transfer it created (transfer_id), and
-- lookups go through it: transfers.idempotency_key is kept for reference but
-- is no longer unique. transfers is append-only, so nothing is updated there.
-- =====================================================================

ALTER TABLE transfers DROP CONSTRAINT transfers_idempotency_key_fkey;
ALTER TABLE transfers DROP CONSTRAINT transfers_idempotency_key_key;
ALTER TABLE idempotency_keys DROP CONSTRAINT idempotency_keys_pkey;

ALTER TABLE idempotency_keys
    ADD COLUMN id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    ADD COLUMN user_id     BIGINT REFERENCES users (id),
    ADD COLUMN transfer_id BIGINT UNIQUE REFERENCES transfers (id);

-- Existing keys: link each to its transfer, and scope it to the payer wallet's
-- owner, the only user (besides an admin) who could have sent it. Wallets with
-- no owner keep the NULL scope.
UPDATE idempotency_keys k
   SET transfer_id = t.id,
       user_id     = a.owner_user_id
  FROM transfers t
  JOIN accounts a ON a.id = t.from_account_id
 WHERE t.idempotency_key = k.key;

ALTER TABLE idempotency_keys
    ADD CONSTRAINT idempotency_keys_user_key UNIQUE NULLS NOT DISTINCT (user_id, key);

CREATE INDEX idx_transfers_idempotency_key ON transfers (idempotency_key);
