package com.zerosum.ledger.risk;

/**
 * The limits {@link DailyLimitTest} and {@link VelocityTest} run with. Identical properties mean Spring builds
 * ONE test context (and one Postgres container) for both classes.
 */
final class LimitRules {

    static final long DAILY = 25_000;           // ₹250.00 out of one wallet per day
    static final int VELOCITY = 3;              // transfers per wallet...
    static final int WINDOW_SECONDS = 60;       // ...per minute

    static final String OUTBOX_OFF = "ledger.outbox.enabled=false";
    static final String EXPIRY_OFF = "ledger.transfers.hold-expiry.enabled=false";
    static final String DAILY_PROP = "ledger.risk.daily-outgoing-paise=25000";
    static final String VELOCITY_PROP = "ledger.risk.velocity.max-transfers=3";
    static final String WINDOW_PROP = "ledger.risk.velocity.window=60s";

    private LimitRules() {
    }
}
