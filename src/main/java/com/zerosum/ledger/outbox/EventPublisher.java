package com.zerosum.ledger.outbox;

/**
 * Where events go. Returning normally means "delivered"; throwing means "try again later".
 * Implementations: {@link InAppEventPublisher} (default) and {@link KafkaEventPublisher}.
 */
public interface EventPublisher {
    void publish(OutboxEvent event);
}
