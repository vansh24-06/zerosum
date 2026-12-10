package com.zerosum.ledger.risk;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

/** Insert-only access to the risk tables, and the ledger reads the rules are computed from. */
@Repository
public class RiskRepository {

    private static final RowMapper<RiskDecision> DECISION_MAPPER = (rs, n) -> new RiskDecision(
            rs.getLong("id"),
            rs.getObject("user_id", Long.class),
            rs.getLong("from_account_id"),
            rs.getLong("to_account_id"),
            rs.getLong("amount_paise"),
            rs.getString("idempotency_key"),
            RiskRule.valueOf(rs.getString("rule")),
            rs.getString("reason"),
            rs.getObject("created_at", OffsetDateTime.class));

    private final JdbcClient jdbc;

    public RiskRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public long insertDecision(Long userId, long from, long to, long amountPaise, String idempotencyKey,
                               RiskRule rule, String reason, Instant at) {
        return jdbc.sql("""
                        INSERT INTO risk_decisions (user_id, from_account_id, to_account_id, amount_paise,
                                                    idempotency_key, rule, reason, created_at)
                        VALUES (:user, :from, :to, :amount, :key, :rule, :reason, :at)
                        RETURNING id
                        """)
                .param("user", userId, Types.BIGINT)
                .param("from", from)
                .param("to", to)
                .param("amount", amountPaise)
                .param("key", idempotencyKey)
                .param("rule", rule.name())
                .param("reason", reason)
                .param("at", utc(at))
                .query(Long.class)
                .single();
    }

    /**
     * Money that left the account since {@code since}: the sum of its DEBIT ledger entries. Straight from the
     * ledger, so it can't drift from it; idx_ledger_entries_debits_by_time makes it a scan of just those rows.
     */
    public long debitsSince(long accountId, Instant since) {
        return jdbc.sql("""
                        SELECT COALESCE(SUM(amount_paise), 0)
                          FROM ledger_entries
                         WHERE account_id = :account AND direction = 'DEBIT' AND created_at >= :since
                        """)
                .param("account", accountId)
                .param("since", utc(since))
                .query(Long.class)
                .single();
    }

    /**
     * How many of the account's latest {@code n} transfers (as payer) were created after {@code after}. Reads
     * at most n rows, newest first, through idx_transfers_from_account: if all n are inside the window, the
     * wallet has used up its rate, however many older transfers it has.
     */
    public int recentTransfersFrom(long accountId, int n, Instant after) {
        return jdbc.sql("""
                        SELECT COUNT(*)
                          FROM (SELECT created_at FROM transfers
                                 WHERE from_account_id = :account
                                 ORDER BY id DESC LIMIT :n) latest
                         WHERE latest.created_at > :after
                        """)
                .param("account", accountId)
                .param("n", n)
                .param("after", utc(after))
                .query(Integer.class)
                .single();
    }

    /**
     * When {@code from} first paid {@code to}; empty if it never has. One row of idx_transfers_from_to (V13),
     * however many transfers the pair has made since.
     */
    public Optional<Instant> firstTransferAt(long from, long to) {
        return jdbc.sql("""
                        SELECT created_at FROM transfers
                         WHERE from_account_id = :from AND to_account_id = :to
                         ORDER BY id LIMIT 1
                        """)
                .param("from", from)
                .param("to", to)
                .query(OffsetDateTime.class)
                .optional()
                .map(OffsetDateTime::toInstant);
    }

    /**
     * Everything {@code from} has sent {@code to}, whatever happened to it later (failed hold, reversal), as for
     * the daily limit. Only asked while the pair is in cooling-off, so it reads a handful of rows.
     */
    public long sentTo(long from, long to) {
        return jdbc.sql("""
                        SELECT COALESCE(SUM(amount_paise), 0) FROM transfers
                         WHERE from_account_id = :from AND to_account_id = :to
                        """)
                .param("from", from)
                .param("to", to)
                .query(Long.class)
                .single();
    }

    /** Keyset page, newest first: decisions with id below {@code beforeId} (all, if null). */
    public List<RiskDecision> decisions(Long beforeId, int limit) {
        return jdbc.sql("SELECT * FROM risk_decisions WHERE id < :before ORDER BY id DESC LIMIT :limit")
                .param("before", beforeId == null ? Long.MAX_VALUE : beforeId)
                .param("limit", limit)
                .query(DECISION_MAPPER)
                .list();
    }

    static OffsetDateTime utc(Instant at) {
        return OffsetDateTime.ofInstant(at, ZoneOffset.UTC);
    }
}
