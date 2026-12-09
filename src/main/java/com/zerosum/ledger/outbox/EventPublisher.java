package com.zerosum.ledger.outbox;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Where events go. Implementations: {@link InAppEventPublisher} (default) and {@link KafkaEventPublisher}.
 */
public interface EventPublisher {

    /** Delivers one event. Returning normally means "delivered"; throwing means "try again later". */
    void publish(OutboxEvent event);

    /**
     * Delivers a batch, in the given (outbox id) order. Never throws for a single event's failure: the result
     * says, per event, whether it was delivered. Events not in {@code sent} or {@code failed} were
     * <em>skipped</em>: not attempted, because an earlier event in the batch for one of their accounts failed,
     * and sending them first would break that account's order.
     *
     * <p>This default sends one event at a time. {@link KafkaEventPublisher} overrides it to send concurrently.
     */
    default BatchResult publishAll(List<OutboxEvent> events) {
        Set<Long> blocked = new HashSet<>();
        List<Long> sent = new ArrayList<>();
        Map<Long, String> failed = new LinkedHashMap<>();
        for (OutboxEvent event : events) {
            if (event.accountIds().stream().anyMatch(blocked::contains)) {
                blocked.addAll(event.accountIds());
                continue;
            }
            try {
                publish(event);
                sent.add(event.id());
            } catch (RuntimeException e) {
                failed.put(event.id(), String.valueOf(e));
                blocked.addAll(event.accountIds());
            }
        }
        return new BatchResult(sent, failed);
    }

    /**
     * @param sent   outbox ids that were delivered (for Kafka: every record acknowledged)
     * @param failed outbox id → error, for events whose delivery was attempted and failed
     */
    record BatchResult(List<Long> sent, Map<Long, String> failed) {
    }
}
