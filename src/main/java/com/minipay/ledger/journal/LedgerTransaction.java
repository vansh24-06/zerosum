package com.minipay.ledger.journal;

import com.minipay.ledger.common.Direction;

import java.time.OffsetDateTime;
import java.util.List;

/** A posted (and therefore immutable) ledger transaction with its entries. */
public record LedgerTransaction(long id, String description, OffsetDateTime createdAt, List<Entry> entries) {

    public record Entry(long id, long transactionId, long accountId, Direction direction, long amountPaise,
                        OffsetDateTime createdAt) {
    }
}
