package com.zerosum.ledger.outbox;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.UUID;

@Repository
public class OutboxRepository {

    private final JdbcClient jdbc;
    private final JsonMapper json;

    public OutboxRepository(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** MANDATORY: refuses to run outside the caller's transaction, which is the whole point of an outbox. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void add(long transferEventId, TransferChanged change) {
        jdbc.sql("""
                        INSERT INTO outbox (transfer_event_id, transfer_id, event_type, payload,
                                            from_account_id, to_account_id)
                        VALUES (:transferEventId, :transferId, :type, :payload, :from, :to)
                        """)
                .param("transferEventId", transferEventId)
                .param("transferId", change.transferId())
                .param("from", change.fromAccountId())
                .param("to", change.toAccountId())
                .param("type", "transfer." + change.toStatus().toLowerCase(java.util.Locale.ROOT))
                .param("payload", json.writeValueAsString(change))
                .update();
    }

    /** A claimed row. {@code waits}: an older unsent event for one of its accounts is NOT in this batch. */
    public record Claimed(OutboxEvent event, boolean waits) {
    }

    /**
     * Locks up to {@code limit} of the oldest due events, in id order. SKIP LOCKED lets several relays run:
     * each gets rows the others haven't locked. A row comes back with {@code waits = true} when an older
     * unsent event for one of its accounts is outside this batch (locked by another relay, or backing off
     * after a failure): publishing it now could overtake that event, so the caller must hold it back.
     * Older events INSIDE the batch don't make it wait: the caller publishes the batch in order.
     */
    public List<Claimed> claimBatch(int limit) {
        return jdbc.sql("""
                        WITH batch AS (
                            SELECT id FROM outbox
                             WHERE sent_at IS NULL AND next_attempt_at <= now()
                             ORDER BY id
                             LIMIT :limit
                               FOR UPDATE SKIP LOCKED
                        )
                        SELECT o.id, o.event_id, o.transfer_id, o.event_type, o.payload,
                               o.from_account_id, o.to_account_id,
                               EXISTS (SELECT 1 FROM outbox earlier
                                        WHERE earlier.sent_at IS NULL
                                          AND earlier.id < o.id
                                          AND earlier.id NOT IN (SELECT id FROM batch)
                                          AND (earlier.from_account_id IN (o.from_account_id, o.to_account_id)
                                            OR earlier.to_account_id IN (o.from_account_id, o.to_account_id)))
                                   AS waits
                          FROM outbox o JOIN batch USING (id)
                         ORDER BY o.id
                        """)
                .param("limit", limit)
                .query((rs, n) -> new Claimed(new OutboxEvent(rs.getLong("id"), rs.getObject("event_id", UUID.class),
                        rs.getLong("transfer_id"), rs.getString("event_type"), rs.getString("payload"),
                        rs.getLong("from_account_id"), rs.getLong("to_account_id")), rs.getBoolean("waits")))
                .list();
    }

    /** One UPDATE for the whole batch. */
    public void markSent(List<Long> ids) {
        if (ids.isEmpty()) {
            return;
        }
        jdbc.sql("""
                        UPDATE outbox SET sent_at = now(), attempts = attempts + 1, last_error = NULL
                         WHERE id = ANY(:ids)
                        """)
                .param("ids", ids.toArray(Long[]::new))
                .update();
    }

    /** Retries after 1s, 2s, 4s... capped at about a minute. Never gives up: at-least-once. */
    public void markFailed(long id, String error) {
        jdbc.sql("""
                        UPDATE outbox
                           SET attempts = attempts + 1,
                               next_attempt_at = now() + interval '1 second' * power(2, least(attempts, 6)),
                               last_error = left(:error, 500)
                         WHERE id = :id
                        """)
                .param("error", error)
                .param("id", id)
                .update();
    }
}
