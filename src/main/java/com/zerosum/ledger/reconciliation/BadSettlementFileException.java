package com.zerosum.ledger.reconciliation;

/** The file, or the request for one, is invalid. Nothing is recorded. */
public class BadSettlementFileException extends RuntimeException {
    public BadSettlementFileException(String message) {
        super(message);
    }
}
