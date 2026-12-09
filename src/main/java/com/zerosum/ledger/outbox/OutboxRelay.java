package com.zerosum.ledger.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Publishes outbox events at least once, a batch per transaction. The order is publish THEN mark sent:
 * if we die in between, Postgres rolls back, the rows are still unsent, and they are published again.
 *
 * <p>One batch = one claim query, one wait for all acks, one UPDATE for everything delivered, one commit.
 * Batching spreads the fixed costs (commit flush, network round trip) over many events instead of paying
 * them per event.
 */
@Component
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    static final int DEFAULT_BATCH_SIZE = 500;

    private final OutboxRepository outbox;
    private final EventPublisher publisher;
    private final TransactionTemplate tx;
    private final int batchSize;

    public OutboxRelay(OutboxRepository outbox, EventPublisher publisher, TransactionTemplate tx) {
        this(outbox, publisher, tx, DEFAULT_BATCH_SIZE);
    }

    // Two constructors: @Autowired tells Spring which one to use.
    @Autowired
    public OutboxRelay(OutboxRepository outbox, EventPublisher publisher, TransactionTemplate tx,
                       @Value("${ledger.outbox.batch-size:" + DEFAULT_BATCH_SIZE + "}") int batchSize) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("ledger.outbox.batch-size must be at least 1");
        }
        this.outbox = outbox;
        this.publisher = publisher;
        this.tx = tx;
        this.batchSize = batchSize;
    }

    /**
     * Claims one batch and publishes what may go now. Returns false when nothing was attempted (nothing due,
     * or everything due must wait behind an older event), so {@link #drain} stops instead of spinning.
     */
    public boolean publishNext() {
        return Boolean.TRUE.equals(tx.execute(status -> {
            List<OutboxEvent> ready = inOrder(outbox.claimBatch(batchSize));
            if (ready.isEmpty()) {
                return false;
            }
            EventPublisher.BatchResult result = publisher.publishAll(ready);
            outbox.markSent(result.sent());
            result.failed().forEach((id, error) -> {
                log.warn("Publishing outbox event {} failed, will retry: {}", id, error);
                outbox.markFailed(id, error);
            });
            // Skipped events (behind a failure on the same account) are left untouched: still due, still
            // ordered behind the failed one, which now backs off.
            return true;
        }));
    }

    /** Publishes everything that is due now. A failed event is not due again until its backoff ends. */
    public void drain() {
        while (!Thread.currentThread().isInterrupted() && publishNext()) {
            // keep going
        }
    }

    /**
     * Drops rows that must wait: those behind an older event outside the batch, and, transitively, later rows
     * in the batch that share an account with a dropped one.
     */
    static List<OutboxEvent> inOrder(List<OutboxRepository.Claimed> batch) {
        Set<Long> held = new HashSet<>();
        List<OutboxEvent> ready = new ArrayList<>();
        for (OutboxRepository.Claimed c : batch) {
            OutboxEvent e = c.event();
            if (c.waits() || e.accountIds().stream().anyMatch(held::contains)) {
                held.addAll(e.accountIds());
            } else {
                ready.add(e);
            }
        }
        return ready;
    }
}
