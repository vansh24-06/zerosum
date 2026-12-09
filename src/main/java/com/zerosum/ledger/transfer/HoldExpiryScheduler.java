package com.zerosum.ledger.transfer;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Runs {@link HoldExpiry} in the background. {@code @Scheduled(fixedDelay)} waits the delay AFTER each
 * run ends, so runs never overlap in one instance. Tests turn it off with
 * {@code ledger.transfers.hold-expiry.enabled=false} and call {@link HoldExpiry} themselves.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "ledger.transfers.hold-expiry.enabled", matchIfMissing = true)
public class HoldExpiryScheduler {

    private final HoldExpiry holdExpiry;

    public HoldExpiryScheduler(HoldExpiry holdExpiry) {
        this.holdExpiry = holdExpiry;
    }

    @Scheduled(fixedDelayString = "${ledger.transfers.hold-expiry.interval:30s}")
    void run() {
        holdExpiry.releaseExpired();
    }
}
