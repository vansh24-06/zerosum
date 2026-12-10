package com.zerosum.ledger.risk;

import java.time.OffsetDateTime;

/**
 * One change of a kill switch: a wallet frozen or unfrozen ({@code accountId} set), or all transfers paused or
 * resumed ({@code accountId} null). {@code on} is "frozen" or "paused".
 */
public record SwitchEvent(long id, Long accountId, boolean on, long adminUserId, String reason,
                          OffsetDateTime createdAt) {
}
