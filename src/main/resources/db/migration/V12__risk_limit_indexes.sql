-- =====================================================================
-- Phase 7: risk engine, part 2: indexes for the daily limit
--
-- The daily limit is "sum of this wallet's DEBIT entries since midnight",
-- computed from the ledger on every transfer. This partial index holds only
-- debit rows, ordered by (account, time), and carries the amount: the sum
-- is an index-only scan of today's debits for one wallet, not of its whole
-- history.
--
-- The velocity rule needs no new index: it reads a wallet's latest N
-- transfers through idx_transfers_from_account (V10).
--
-- Not CONCURRENTLY, for the same reason as V10 (Flyway runs each migration
-- in a transaction).
-- =====================================================================

CREATE INDEX IF NOT EXISTS idx_ledger_entries_debits_by_time
    ON ledger_entries (account_id, created_at) INCLUDE (amount_paise)
    WHERE direction = 'DEBIT';
