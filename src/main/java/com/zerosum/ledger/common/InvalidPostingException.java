package com.zerosum.ledger.common;

/** Thrown when a posting breaks a ledger rule (unbalanced, non-positive amount, ...). */
public class InvalidPostingException extends RuntimeException {
    public InvalidPostingException(String message) {
        super(message);
    }
}
