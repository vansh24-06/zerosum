package com.zerosum.ledger.outbox;

/** JSON payload of an outbox event. Statuses are strings so consumers don't depend on our enum. */
public record TransferChanged(long transferId, String fromStatus, String toStatus, long fromAccountId,
                              long toAccountId, long amountPaise, String reason) {
}
