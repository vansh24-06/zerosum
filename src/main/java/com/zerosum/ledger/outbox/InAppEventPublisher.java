package com.zerosum.ledger.outbox;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

/**
 * Delivers events to consumers in this process. Each consumer gets its OWN transaction
 * (REQUIRES_NEW), separate from the relay's, so delivery behaves like a real broker: a crash
 * after delivery but before "sent" is recorded causes a redelivery. The default publisher; set
 * {@code ledger.events.publisher=kafka} to use {@link KafkaEventPublisher} instead.
 */
@Component
@ConditionalOnProperty(name = "ledger.events.publisher", havingValue = "in-app", matchIfMissing = true)
public class InAppEventPublisher implements EventPublisher {

    private final List<EventConsumer> consumers;
    private final JdbcClient jdbc;
    private final TransactionTemplate newTransaction;

    public InAppEventPublisher(List<EventConsumer> consumers, JdbcClient jdbc, PlatformTransactionManager txManager) {
        this.consumers = consumers;
        this.jdbc = jdbc;
        this.newTransaction = new TransactionTemplate(txManager);
        this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Override
    public void publish(OutboxEvent event) {
        for (EventConsumer consumer : consumers) {
            newTransaction.executeWithoutResult(status -> {
                // The claim and the consumer's work commit together, so a duplicate is always skipped
                // and a failed attempt is always retried.
                if (claim(consumer.name(), event)) {
                    consumer.handle(event);
                }
            });
        }
    }

    private boolean claim(String consumer, OutboxEvent event) {
        return jdbc.sql("""
                        INSERT INTO processed_events (consumer, event_id) VALUES (:consumer, :eventId)
                        ON CONFLICT DO NOTHING
                        """)
                .param("consumer", consumer)
                .param("eventId", event.eventId())
                .update() == 1;
    }
}
