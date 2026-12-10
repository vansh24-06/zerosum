-- =====================================================================
-- Phase 7: risk engine, part 3: cooling-off for new payees
--
-- For a set period after a wallet first pays someone, the total it may
-- send them is capped. Each transfer asks "when did this wallet first pay
-- this payee, and how much has it sent them?": both answered from the
-- transfers table (append-only), through this index, reading only that
-- pair's rows.
-- =====================================================================

CREATE INDEX IF NOT EXISTS idx_transfers_from_to ON transfers (from_account_id, to_account_id, id);
