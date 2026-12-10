package com.zerosum.ledger.journal;

import com.zerosum.ledger.common.Direction;

import java.time.OffsetDateTime;

/**
 * A statement line: the {@link LedgerTransaction.Entry} fields plus its transaction's description, so a
 * statement reads "dinner" instead of only a transaction id. Read-only; used by the statement endpoint.
 */
public record StatementEntry(long id, long transactionId, long accountId, Direction direction, long amountPaise,
                             OffsetDateTime createdAt, String description) {
}
