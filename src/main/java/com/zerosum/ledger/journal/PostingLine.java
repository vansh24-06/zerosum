package com.zerosum.ledger.journal;

import com.zerosum.ledger.common.Direction;

/** One leg of a posting: move {@code amountPaise} on {@code accountId}, on the given side. */
public record PostingLine(long accountId, Direction direction, long amountPaise) {

    public static PostingLine debit(long accountId, long amountPaise) {
        return new PostingLine(accountId, Direction.DEBIT, amountPaise);
    }

    public static PostingLine credit(long accountId, long amountPaise) {
        return new PostingLine(accountId, Direction.CREDIT, amountPaise);
    }
}
