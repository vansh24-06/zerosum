package com.zerosum.ledger.outbox;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.util.Optional;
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

    /**
     * Locks the oldest event that is due. SKIP LOCKED lets several publishers work in parallel;
     * NOT EXISTS keeps each ACCOUNT's events in order by holding back any event while an older unsent one
     * touches either of its accounts. (That also keeps one transfer's events in order: same accounts.)
     */
    public Optional<OutboxEvent> claimNext() {
        return jdbc.sql("""
                        SELECT o.id, o.event_id, o.transfer_id, o.event_type, o.payload,
                               o.from_account_id, o.to_account_id
                          FROM outbox o
                         WHERE o.sent_at IS NULL
                           AND o.next_attempt_at <= now()
                           AND NOT EXISTS (SELECT 1 FROM outbox earlier
                                            WHERE earlier.sent_at IS NULL
                                              AND earlier.id < o.id
                                              AND (earlier.from_account_id IN (o.from_account_id, o.to_account_id)
                                                OR earlier.to_account_id IN (o.from_account_id, o.to_account_id)))
                         ORDER BY o.id
                         LIMIT 1
                           FOR UPDATE OF o SKIP LOCKED
                        """)
                .query((rs, n) -> new OutboxEvent(rs.getLong("id"), rs.getObject("event_id", UUID.class),
                        rs.getLong("transfer_id"), rs.getString("event_type"), rs.getString("payload"),
                        rs.getLong("from_account_id"), rs.getLong("to_account_id")))
                .optional();
    }

    public void markSent(long id) {
        jdbc.sql("UPDATE outbox SET sent_at = now(), attempts = attempts + 1, last_error = NULL WHERE id = :id")
                .param("id", id)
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
