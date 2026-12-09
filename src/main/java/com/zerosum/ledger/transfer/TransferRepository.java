package com.zerosum.ledger.transfer;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

/** Insert-only access to transfers and their events: status changes are new rows, never updates. */
@Repository
public class TransferRepository {

    private static final RowMapper<Transfer> ROW_MAPPER = (rs, rowNum) -> new Transfer(
            rs.getLong("id"),
            rs.getString("idempotency_key"),
            rs.getLong("from_account_id"),
            rs.getLong("to_account_id"),
            rs.getLong("amount_paise"),
            rs.getString("description"),
            TransferStatus.valueOf(rs.getString("first_status")) == TransferStatus.PENDING,
            TransferStatus.valueOf(rs.getString("status")),
            rs.getLong("ledger_transaction_id"),
            rs.getObject("created_at", OffsetDateTime.class),
            rs.getObject("hold_expires_at", OffsetDateTime.class));

    private static final RowMapper<TransferEvent> EVENT_MAPPER = (rs, rowNum) -> {
        String from = rs.getString("from_status");
        return new TransferEvent(
                rs.getLong("id"),
                rs.getLong("transfer_id"),
                from == null ? null : TransferStatus.valueOf(from),
                TransferStatus.valueOf(rs.getString("to_status")),
                rs.getString("reason"),
                rs.getLong("ledger_transaction_id"),
                rs.getObject("created_at", OffsetDateTime.class));
    };

    private static final String SELECT = """
            SELECT t.*,
                   (SELECT e.to_status FROM transfer_events e WHERE e.transfer_id = t.id ORDER BY e.id LIMIT 1)
                       AS first_status,
                   (SELECT e.to_status FROM transfer_events e WHERE e.transfer_id = t.id ORDER BY e.id DESC LIMIT 1)
                       AS status
              FROM transfers t
            """;

    private final JdbcClient jdbc;

    public TransferRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Tries to claim the key. If another in-flight transaction holds it, Postgres makes this
     * INSERT wait: it returns false once that transaction commits, true if it rolls back.
     */
    public boolean claimKey(String key) {
        return jdbc.sql("INSERT INTO idempotency_keys (key) VALUES (:key) ON CONFLICT DO NOTHING")
                .param("key", key)
                .update() == 1;
    }

    /**
     * Returns the new transfer's id. The caller must add its first event before committing.
     * {@code holdExpiresAt} is null for a one-step transfer.
     */
    public long insert(String key, TransferCommand cmd, long ledgerTransactionId, Instant holdExpiresAt) {
        return jdbc.sql("""
                        INSERT INTO transfers (idempotency_key, from_account_id, to_account_id, amount_paise,
                                               description, ledger_transaction_id, hold_expires_at)
                        VALUES (:key, :from, :to, :amount, :description, :txnId, :expiresAt)
                        RETURNING id
                        """)
                .param("key", key)
                .param("from", cmd.fromAccountId())
                .param("to", cmd.toAccountId())
                .param("amount", cmd.amountPaise())
                .param("description", cmd.description())
                .param("txnId", ledgerTransactionId)
                .param("expiresAt",
                        holdExpiresAt == null ? null : OffsetDateTime.ofInstant(holdExpiresAt, ZoneOffset.UTC))
                .query(Long.class)
                .single();
    }

    public long insertEvent(long transferId, TransferStatus from, TransferStatus to, String reason,
                            long ledgerTransactionId) {
        return jdbc.sql("""
                        INSERT INTO transfer_events (transfer_id, from_status, to_status, reason, ledger_transaction_id)
                        VALUES (:transferId, :from, :to, :reason, :txnId)
                        RETURNING id
                        """)
                .param("transferId", transferId)
                .param("from", from == null ? null : from.name())
                .param("to", to.name())
                .param("reason", reason)
                .param("txnId", ledgerTransactionId)
                .query(Long.class)
                .single();
    }

    /**
     * Locks the transfer row; false if it does not exist. Read the status in a SEPARATE statement
     * afterwards: this one's snapshot was taken before any wait for the lock.
     */
    public boolean lock(long id) {
        return jdbc.sql("SELECT id FROM transfers WHERE id = :id FOR UPDATE")
                .param("id", id)
                .query(Long.class)
                .optional()
                .isPresent();
    }

    public Optional<Transfer> findByKey(String key) {
        return jdbc.sql(SELECT + " WHERE t.idempotency_key = :key")
                .param("key", key)
                .query(ROW_MAPPER)
                .optional();
    }

    public Optional<Transfer> findById(long id) {
        return jdbc.sql(SELECT + " WHERE t.id = :id")
                .param("id", id)
                .query(ROW_MAPPER)
                .optional();
    }

    /** Holds that are still PENDING although their time is up, soonest first. Not locked: callers re-check. */
    public List<Long> expiredHolds(Instant now, int limit) {
        return jdbc.sql("""
                        SELECT t.id
                          FROM transfers t
                         WHERE t.hold_expires_at <= :now
                           AND (SELECT e.to_status FROM transfer_events e
                                 WHERE e.transfer_id = t.id ORDER BY e.id DESC LIMIT 1) = 'PENDING'
                         ORDER BY t.hold_expires_at, t.id
                         LIMIT :limit
                        """)
                .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                .param("limit", limit)
                .query(Long.class)
                .list();
    }

    public List<TransferEvent> events(long transferId) {
        return jdbc.sql("SELECT * FROM transfer_events WHERE transfer_id = :id ORDER BY id")
                .param("id", transferId)
                .query(EVENT_MAPPER)
                .list();
    }
}
