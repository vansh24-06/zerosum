package com.minipay.ledger.common;

/** Which side of the account an entry lands on. Amounts are always positive; direction carries the sign. */
public enum Direction {
    DEBIT,
    CREDIT
}
