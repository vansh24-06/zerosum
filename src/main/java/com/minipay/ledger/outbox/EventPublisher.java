package com.minipay.ledger.outbox;

/**
 * Where events go. Returning normally means "delivered"; throwing means "try again later".
 * A Kafka implementation would send with the transfer id as key and wait for the broker's ack.
 */
public interface EventPublisher {
    void publish(OutboxEvent event);
}
