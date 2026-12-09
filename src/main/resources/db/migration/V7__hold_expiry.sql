-- =====================================================================
-- Hardening: holds expire
--
-- A hold (PENDING transfer) parks the payer's money in transfers-in-flight.
-- If nobody completes or fails it before hold_expires_at, a scheduled job
-- fails it with reason 'hold expired': a NEW ledger transaction refunds the
-- payer and a NEW event records it. Nothing is updated or deleted.
--
-- NULL means "never expires": one-step transfers, and holds made before
-- this migration (transfers is append-only, so they can't be backfilled).
-- Adding a nullable column does not fire the append-only row triggers.
-- =====================================================================

ALTER TABLE transfers ADD COLUMN hold_expires_at TIMESTAMPTZ;

-- The job's query: holds whose time is up, soonest first.
CREATE INDEX idx_transfers_hold_expiry ON transfers (hold_expires_at, id) WHERE hold_expires_at IS NOT NULL;
