package com.minipay.ledger.outbox;

/** Reacts to events. Runs inside the transaction that records the event as processed. */
public interface EventConsumer {

    /** Stable name: it is part of the deduplication key. */
    String name();

    void handle(OutboxEvent event);
}
