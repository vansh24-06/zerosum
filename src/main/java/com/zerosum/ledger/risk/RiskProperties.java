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
 * @param newPayee           cooling-off: the cap on what a wallet may send a payee it first paid recently
 */
@ConfigurationProperties("ledger.risk")
public record RiskProperties(@DefaultValue("10000000") long maxTransferPaise,
                             @DefaultValue("20000000") long dailyOutgoingPaise,
                             @DefaultValue Velocity velocity,
                             @DefaultValue NewPayee newPayee) {

    /** At most {@code maxTransfers} new transfers from one wallet in any {@code window}. */
    public record Velocity(@DefaultValue("10") int maxTransfers, @DefaultValue("60s") Duration window) {
    }

    /**
     * For {@code period} after a wallet's first transfer to a payee, everything it sends that payee together
     * may not pass {@code capPaise}. Limits the damage when a scammer talks someone into paying a new account.
     */
    public record NewPayee(@DefaultValue("500000") long capPaise, @DefaultValue("24h") Duration period) {
    }
}
