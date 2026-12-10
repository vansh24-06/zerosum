package com.zerosum.ledger.risk;

/** A risk rule said no. Answered with 422 and {@code "code": rule}; no money moved. */
public class RiskRefusedException extends RuntimeException {

    private final RiskRule rule;

    public RiskRefusedException(RiskRule rule, String message) {
        super(message);
        this.rule = rule;
    }

    public RiskRule rule() {
        return rule;
    }
}
