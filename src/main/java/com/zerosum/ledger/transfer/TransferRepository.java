package com.zerosum.ledger.transfer;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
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

    /**
     * One key in one user's scope. Two separate conditions rather than {@code IS NOT DISTINCT FROM}: Postgres
     * can use the unique (user_id, key) index for {@code = :user} and for {@code IS NULL}, not for the latter.
     */
    private static String scope(Long userId) {
        return userId == null ? "k.key = :key AND k.user_id IS NULL" : "k.key = :key AND k.user_id = :user";
    }

    private final JdbcClient jdbc;
    private final Clock clock;

    public TransferRepository(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /**
     * Tries to claim the key in this user's scope ({@code userId} null: the internal, no-user scope). If
     * another in-flight transaction holds the same (user, key), Postgres makes this INSERT wait: it returns
     * false once that transaction commits, true if it rolls back. Other users' keys never conflict.
     */
    public boolean claimKey(Long userId, String key) {
        return jdbc.sql("INSERT INTO idempotency_keys (user_id, key) VALUES (:user, :key) ON CONFLICT DO NOTHING")
                .param("user", userId, Types.BIGINT)
                .param("key", key)
                .update() == 1;
    }

    /** Points the claimed key at the transfer it created (same transaction as the claim). */
    public void linkKey(Long userId, String key, long transferId) {
        var update = jdbc.sql("UPDATE idempotency_keys k SET transfer_id = :transferId WHERE " + scope(userId))
                .param("transferId", transferId)
                .param("key", key);
        int linked = (userId == null ? update : update.param("user", userId)).update();
        if (linked != 1) {
            throw new IllegalStateException("Idempotency key was not claimed: " + key);
        }
    }

    /**
     * Returns the new transfer's id. The caller must add its first event before committing.
     * {@code holdExpiresAt} is null for a one-step transfer. {@code created_at} comes from the injected clock,
     * like the ledger's: the velocity and new-payee rules measure their windows from it.
     */
    public long insert(String key, TransferCommand cmd, long ledgerTransactionId, Instant holdExpiresAt) {
        return jdbc.sql("""
                        INSERT INTO transfers (idempotency_key, from_account_id, to_account_id, amount_paise,
                                               description, ledger_transaction_id, hold_expires_at, created_at)
                        VALUES (:key, :from, :to, :amount, :description, :txnId, :expiresAt, :now)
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
                .param("now", OffsetDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC))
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

    /** The transfer this user created with this key; another user's transfer is never found. */
    public Optional<Transfer> findByKey(Long userId, String key) {
        var query = jdbc.sql(SELECT + " JOIN idempotency_keys k ON k.transfer_id = t.id WHERE " + scope(userId))
                .param("key", key);
        return (userId == null ? query : query.param("user", userId)).query(ROW_MAPPER).optional();
    }

    public Optional<Transfer> findById(long id) {
        return jdbc.sql(SELECT + " WHERE t.id = :id")
                .param("id", id)
                .query(ROW_MAPPER)
                .optional();
    }

    /**
     * Keyset page, newest first: up to {@code limit} transfers with id below {@code beforeId} (all, if null).
     * Each filter applies only when non-null: {@code visibleToUser} keeps transfers whose payer or payee
     * account that user owns; {@code accountId} keeps those paying from or to that account; {@code status}
     * keeps those whose latest event has that status.
     */
    public List<Transfer> page(Long visibleToUser, Long accountId, TransferStatus status, Long beforeId,
                               int limit) {
        var query = jdbc.sql(visibleToUser == null && accountId == null ? allSql(status) : byAccountSql(visibleToUser, accountId, status))
                .param("before", beforeId == null ? Long.MAX_VALUE : beforeId)
                .param("limit", limit);
        if (visibleToUser != null) {
            query = query.param("user", visibleToUser);
        }
        if (accountId != null) {
            query = query.param("account", accountId);
        }
        if (status != null) {
            query = query.param("status", status.name());
        }
        return query.query(ROW_MAPPER).list();
    }

    /** Every transfer: walk the primary key backwards from the cursor and stop at {@code limit}. */
    private static String allSql(TransferStatus status) {
        return "SELECT * FROM (" + SELECT + " WHERE t.id < :before) s"
                + (status == null ? "" : " WHERE s.status = :status")
                + " ORDER BY s.id DESC LIMIT :limit";
    }

    /**
     * Transfers from or to some wallets (a user's, or one account), via the indexes of V10. The newest
     * {@code limit} paid FROM those wallets and the newest {@code limit} paid TO them are each a short scan of
     * their own index; UNION merges them (a transfer between two of them appears once) and the newest
     * {@code limit} of the merge are the page. That is exact: each row of the true page is within the newest
     * {@code limit} of its own side. The status filter sits inside both sides, so a filtered page is never cut
     * short. LATERAL ... LIMIT 1 fetches each chosen row by primary key: without the LIMIT, Postgres folds it
     * into a plain join and may scan the whole table to find those few rows.
     */
    private static String byAccountSql(Long visibleToUser, Long accountId, TransferStatus status) {
        String wallets = accountId == null ? "SELECT a.id FROM accounts a WHERE a.owner_user_id = :user"
                : visibleToUser == null ? ":account"
                : "SELECT a.id FROM accounts a WHERE a.id = :account AND a.owner_user_id = :user";
        // A plain string, not a text block: a text block would strip the leading space.
        String statusFilter = status == null ? ""
                : " AND (SELECT e.to_status FROM transfer_events e WHERE e.transfer_id = x.id"
                + " ORDER BY e.id DESC LIMIT 1) = :status";
        String side = """
                (SELECT x.id FROM transfers x
                  WHERE x.%s IN (%s) AND x.id < :before%s
                  ORDER BY x.id DESC LIMIT :limit)""";
        return """
                SELECT s.*
                  FROM (SELECT id FROM (%s UNION %s) u ORDER BY id DESC LIMIT :limit) ids
                 CROSS JOIN LATERAL (%s WHERE t.id = ids.id LIMIT 1) s
                 ORDER BY s.id DESC
                """.formatted(side.formatted("from_account_id", wallets, statusFilter),
                side.formatted("to_account_id", wallets, statusFilter), SELECT);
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
