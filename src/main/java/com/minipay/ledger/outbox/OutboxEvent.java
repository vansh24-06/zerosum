package com.minipay.ledger.outbox;

import java.util.UUID;

/** An event as published. {@code eventId} stays the same on every redelivery: consumers deduplicate on it. */
public record OutboxEvent(long id, UUID eventId, long transferId, String eventType, String payload) {
}
