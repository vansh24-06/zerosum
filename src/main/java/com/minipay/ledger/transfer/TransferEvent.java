package com.minipay.ledger.transfer;

import java.time.OffsetDateTime;

/** One line of a transfer's audit trail. {@code fromStatus} is null for the first event. */
public record TransferEvent(long id, long transferId, TransferStatus fromStatus, TransferStatus toStatus,
                            String reason, long ledgerTransactionId, OffsetDateTime createdAt) {
}
