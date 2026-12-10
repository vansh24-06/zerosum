-- =====================================================================
-- Indexes for listing transfers by wallet (GET /transfers for a user, or with ?accountId=)
--
-- (account, id) keeps one wallet's transfers in id order, so "the newest N paid FROM these wallets
-- before the cursor" is a short index-only scan, and the same for "paid TO". TransferRepository.page
-- reads both and merges them. Without these, the list walked the whole table newest first and filtered:
-- a user with no transfers read every row.
--
-- Not CONCURRENTLY: Flyway runs each migration in a transaction, where CONCURRENTLY is not allowed. Building
-- an index blocks writes to transfers until it finishes; at this table's size that is a moment. On a big
-- live table, create them CONCURRENTLY by hand first: IF NOT EXISTS then makes this migration a no-op.
-- =====================================================================

CREATE INDEX IF NOT EXISTS idx_transfers_from_account ON transfers (from_account_id, id);
CREATE INDEX IF NOT EXISTS idx_transfers_to_account   ON transfers (to_account_id, id);
