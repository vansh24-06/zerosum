package com.zerosum.ledger.reconciliation;

/** A settlement according to the ledger. The amount is summed from ledger entries. */
public record LedgerItem(String reference, long transferEventId, long amountPaise) {
}
