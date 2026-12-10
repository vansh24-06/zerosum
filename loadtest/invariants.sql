-- Ledger invariants, checked straight in Postgres after a load test (loadtest/run.sh).
-- Each block RAISEs, failing the run, if an invariant is broken; otherwise prints what it checked.
\set ON_ERROR_STOP on

-- 1. Across the whole ledger, debits equal credits.
DO $$
DECLARE diff BIGINT;
BEGIN
    SELECT COALESCE(SUM(CASE direction WHEN 'DEBIT' THEN amount_paise ELSE -amount_paise END), 0)
      INTO diff FROM ledger_entries;
    IF diff <> 0 THEN RAISE EXCEPTION 'ledger out of balance by % paise', diff; END IF;
    RAISE NOTICE 'ok: whole ledger balances (debits - credits = 0)';
END $$;

-- 2. Every single transaction balances.
DO $$
DECLARE bad INT;
BEGIN
    SELECT COUNT(*) INTO bad FROM (
        SELECT transaction_id FROM ledger_entries GROUP BY transaction_id
        HAVING SUM(CASE direction WHEN 'DEBIT' THEN amount_paise ELSE -amount_paise END) <> 0) t;
    IF bad > 0 THEN RAISE EXCEPTION '% unbalanced transactions', bad; END IF;
    RAISE NOTICE 'ok: every transaction balances';
END $$;

-- 3. No customer wallet is overdrawn. A wallet is a LIABILITY: its balance is credits - debits.
DO $$
DECLARE overdrawn INT;
BEGIN
    SELECT COUNT(*) INTO overdrawn FROM (
        SELECT a.id FROM accounts a JOIN ledger_entries e ON e.account_id = a.id
         WHERE a.type = 'LIABILITY' AND a.owner_user_id IS NOT NULL
         GROUP BY a.id
        HAVING SUM(CASE e.direction WHEN 'CREDIT' THEN e.amount_paise ELSE -e.amount_paise END) < 0) t;
    IF overdrawn > 0 THEN RAISE EXCEPTION '% wallets overdrawn', overdrawn; END IF;
    RAISE NOTICE 'ok: no wallet is overdrawn';
END $$;

-- 4. One transfer per idempotency key, per user: every transfer is linked from exactly one
--    (user, key) claim, and a claim links at most one transfer (also UNIQUE constraints; this
--    shows they held under load). The same key from two users is two claims, so it may appear twice.
DO $$
DECLARE dupes INT;
BEGIN
    SELECT COUNT(*) INTO dupes FROM transfers t
     WHERE (SELECT COUNT(*) FROM idempotency_keys k WHERE k.transfer_id = t.id) <> 1;
    IF dupes > 0 THEN RAISE EXCEPTION '% transfers are not linked from exactly one key', dupes; END IF;
    SELECT COUNT(*) INTO dupes FROM (
        SELECT 1 FROM idempotency_keys GROUP BY user_id, key HAVING COUNT(*) > 1) d;
    IF dupes > 0 THEN RAISE EXCEPTION '% idempotency keys moved money twice', dupes; END IF;
    RAISE NOTICE 'ok: no idempotency key moved money twice';
END $$;

-- What happened, for the record.
SELECT (SELECT COUNT(*) FROM transfers)                          AS transfers,
       (SELECT COUNT(*) FROM ledger_entries)                     AS ledger_entries,
       (SELECT COUNT(*) FROM outbox WHERE sent_at IS NULL)       AS outbox_unsent;
