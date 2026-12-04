package com.zerosum.ledger.transfer;

import java.util.Set;

/** The state machine. The same transitions are enforced by a CHECK in V3__transfer_lifecycle.sql. */
public enum TransferStatus {
    PENDING, COMPLETED, FAILED, REVERSED;

    public boolean canBecome(TransferStatus next) {
        Set<TransferStatus> allowed = switch (this) {
            case PENDING -> Set.of(COMPLETED, FAILED);
            case COMPLETED -> Set.of(REVERSED);
            case FAILED, REVERSED -> Set.of();
        };
        return allowed.contains(next);
    }
}
