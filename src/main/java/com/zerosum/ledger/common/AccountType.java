package com.zerosum.ledger.common;

/**
 * The five classic account types. Each has a "normal side": the direction that
 * increases its balance.
 *
 * <ul>
 *   <li>ASSET, EXPENSE: debit-normal (a debit increases them). E.g. the bank's cash at RBI/NPCI.</li>
 *   <li>LIABILITY, EQUITY, INCOME: credit-normal. E.g. a customer's wallet is money the
 *       bank OWES the customer, so from the bank's books it is a liability.</li>
 * </ul>
 */
public enum AccountType {
    ASSET(Direction.DEBIT),
    EXPENSE(Direction.DEBIT),
    LIABILITY(Direction.CREDIT),
    EQUITY(Direction.CREDIT),
    INCOME(Direction.CREDIT);

    private final Direction normalSide;

    AccountType(Direction normalSide) {
        this.normalSide = normalSide;
    }

    public Direction normalSide() {
        return normalSide;
    }

    /**
     * Converts the raw "debits minus credits" total into a balance a human expects
     * (positive when the account holds/owes money in its normal sense).
     */
    public long balanceFromDebitMinusCredit(long debitMinusCredit) {
        return normalSide == Direction.DEBIT ? debitMinusCredit : Math.negateExact(debitMinusCredit);
    }
}
