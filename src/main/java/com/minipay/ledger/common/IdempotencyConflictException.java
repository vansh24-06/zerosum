package com.minipay.ledger.common;

/** The same idempotency key was reused with a different request body: a client bug. */
public class IdempotencyConflictException extends RuntimeException {
    public IdempotencyConflictException(String message) {
        super(message);
    }
}
