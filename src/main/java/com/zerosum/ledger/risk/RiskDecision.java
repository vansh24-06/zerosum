package com.zerosum.ledger.risk;

import java.time.OffsetDateTime;

/** One refused transfer: who asked ({@code userId}, null for internal callers), what, which rule, why, when. */
public record RiskDecision(long id, Long userId, long fromAccountId, long toAccountId, long amountPaise,
                           String idempotencyKey, RiskRule rule, String reason, OffsetDateTime createdAt) {
}
