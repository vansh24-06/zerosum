package com.zerosum.ledger.risk;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Risk limits, under {@code ledger.risk.*} in application.yaml. All amounts are paise.
 *
 * @param maxTransferPaise the most one transfer may move
 */
@ConfigurationProperties("ledger.risk")
public record RiskProperties(@DefaultValue("10000000") long maxTransferPaise) {
}
