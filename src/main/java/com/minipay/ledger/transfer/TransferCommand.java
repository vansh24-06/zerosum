package com.minipay.ledger.transfer;

/** What the client asked for. A retry with the same idempotency key must carry an identical command. */
public record TransferCommand(long fromAccountId, long toAccountId, long amountPaise, String description) {

    boolean matches(Transfer t) {
        return equals(new TransferCommand(t.fromAccountId(), t.toAccountId(), t.amountPaise(), t.description()));
    }
}
