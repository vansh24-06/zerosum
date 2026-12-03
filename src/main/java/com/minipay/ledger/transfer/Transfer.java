package com.minipay.ledger.transfer;

import java.time.OffsetDateTime;

/** A completed wallet-to-wallet transfer. */
public record Transfer(long id, String idempotencyKey, long fromAccountId, long toAccountId, long amountPaise,
                       String description, long ledgerTransactionId, OffsetDateTime createdAt) {
}
