package com.zerosum.ledger.transfer;

import java.time.OffsetDateTime;

/** A wallet-to-wallet transfer. {@code status} is derived from its latest event; {@code hold} from its first. */
public record Transfer(long id, String idempotencyKey, long fromAccountId, long toAccountId, long amountPaise,
                       String description, boolean hold, TransferStatus status, long ledgerTransactionId,
                       OffsetDateTime createdAt) {
}
