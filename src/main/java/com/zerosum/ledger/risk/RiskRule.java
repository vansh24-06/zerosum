package com.zerosum.ledger.risk;

/**
 * Why a transfer was refused. The name is the stable reason code clients see ({@code "code"} in the 422
 * body) and what {@code risk_decisions.rule} stores. Listed in the order {@link RiskEngine} checks them.
 */
public enum RiskRule {
    /** The global kill switch is on: no transfers at all. */
    TRANSFERS_PAUSED,
    /** The payer's wallet is frozen: nothing may leave it. */
    WALLET_FROZEN,
    /** One transfer above the per-transfer maximum. */
    MAX_AMOUNT,
    /** Too many transfers from this wallet in the velocity window. */
    VELOCITY,
    /** Today's money out of this wallet, plus this transfer, would pass the daily limit. */
    DAILY_LIMIT,
    /** A payee first paid less than the cooling-off period ago: total sent to them is capped. */
    NEW_PAYEE_CAP
}
