package com.minipay.ledger.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Publishes outbox events at least once. The order is publish THEN mark sent: if we die in
 * between, Postgres rolls back, the row is still unsent, and it is published again.
 */
@Component
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final OutboxRepository outbox;
    private final EventPublisher publisher;
    private final TransactionTemplate tx;

    public OutboxRelay(OutboxRepository outbox, EventPublisher publisher, TransactionTemplate tx) {
        this.outbox = outbox;
        this.publisher = publisher;
        this.tx = tx;
    }

    /** Handles one due event in one transaction. Returns false when there is nothing to do. */
    public boolean publishNext() {
        return Boolean.TRUE.equals(tx.execute(status -> {
            OutboxEvent event = outbox.claimNext().orElse(null);
            if (event == null) {
                return false;
            }
            try {
                publisher.publish(event);
            } catch (RuntimeException e) {
                log.warn("Publishing event {} failed, will retry", event.eventId(), e);
                outbox.markFailed(event.id(), String.valueOf(e));
                return true;
            }
            outbox.markSent(event.id());
            return true;
        }));
    }

    /** Publishes everything that is due now. A failed event is not due again until its backoff ends. */
    public void drain() {
        while (!Thread.currentThread().isInterrupted() && publishNext()) {
            // keep going
        }
    }
}
