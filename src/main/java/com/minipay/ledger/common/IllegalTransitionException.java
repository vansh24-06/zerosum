package com.minipay.ledger.common;

/** The transfer's current status does not allow the requested change. */
public class IllegalTransitionException extends RuntimeException {
    public IllegalTransitionException(String message) {
        super(message);
    }
}
