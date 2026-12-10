package com.zerosum.ledger.risk;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * Risk limits, under {@code ledger.risk.*} in application.yaml. All amounts are paise.
 *
 * @param maxTransferPaise   the most one transfer may move
 * @param dailyOutgoingPaise the most that may leave one wallet in a day (midnight to midnight, India time)
 * @param velocity           how many transfers one wallet may start within a sliding window
 */
@ConfigurationProperties("ledger.risk")
public record RiskProperties(@DefaultValue("10000000") long maxTransferPaise,
                             @DefaultValue("20000000") long dailyOutgoingPaise,
                             @DefaultValue Velocity velocity) {

    /** At most {@code maxTransfers} new transfers from one wallet in any {@code window}. */
    public record Velocity(@DefaultValue("10") int maxTransfers, @DefaultValue("60s") Duration window) {
    }
}
