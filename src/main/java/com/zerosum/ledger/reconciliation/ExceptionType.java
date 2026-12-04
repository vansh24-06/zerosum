package com.zerosum.ledger.reconciliation;

public enum ExceptionType {
    /** The ledger settled it; the file does not mention it. */
    MISSING_IN_FILE,
    /** The file mentions it; the ledger did not settle it that day. */
    MISSING_IN_LEDGER,
    /** Both have it, with different amounts. */
    AMOUNT_MISMATCH,
    /** An extra line for a reference already in the file. */
    DUPLICATE_IN_FILE
}
