package com.zerosum.ledger.outbox;

import java.util.List;
import java.util.UUID;

/**
 * An event as published. {@code eventId} stays the same on every redelivery: consumers deduplicate on it.
 * {@code id} (the outbox row id) increases in commit order for any one account.
 */
public record OutboxEvent(long id, UUID eventId, long transferId, String eventType, String payload,
                          long fromAccountId, long toAccountId) {

    /** The wallets this event is about: payer and payee (never the in-flight system account). */
    public List<Long> accountIds() {
        return List.of(fromAccountId, toAccountId);
    }
}
