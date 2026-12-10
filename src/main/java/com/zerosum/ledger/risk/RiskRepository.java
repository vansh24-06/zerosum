package com.zerosum.ledger.risk;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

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

    /** Everything the rules need about one transfer, read in ONE statement. */
    public record Inputs(boolean paused, boolean payerFrozen, int recentTransfers, long spentToday,
                         Instant firstToPayeeAt, long sentToPayee) {
    }

    /**
     * Reads every rule's input in one round trip. The rules run while the payer's row lock is held, and every
     * other transfer from that wallet waits for it: six separate queries meant six round trips inside that
     * critical section. Each part is a short indexed read:
     * <ul>
     *   <li>switches: the latest event, by primary key / idx_wallet_freeze_events_account (V14)</li>
     *   <li>velocity: the payer's latest N transfers, newest first, via idx_transfers_from_account (V10); if all
     *       N are inside the window, the wallet has used up its rate, however many older transfers it has</li>
     *   <li>spent today: SUM of the payer's DEBIT ledger entries since midnight, straight from the ledger so it
     *       can't drift; idx_ledger_entries_debits_by_time (V12) makes it a scan of just those rows</li>
     *   <li>new payee: the pair's first transfer, one row of idx_transfers_from_to (V13); the pair's total
     *       (failed holds and reversals included) is only summed while the window is open: CASE evaluates
     *       only the branch it takes</li>
     * </ul>
     *
     * @param velocityN     read the payer's latest N transfers
     * @param velocityAfter count those created after this
     * @param dayStart      midnight (India) today
     * @param payeeSince    now minus the cooling-off period: a first transfer after it means "still cooling off"
     */
    public Inputs inputs(long from, long to, int velocityN, Instant velocityAfter, Instant dayStart,
                         Instant payeeSince) {
        return jdbc.sql("""
                        SELECT COALESCE((SELECT paused FROM transfer_switch_events ORDER BY id DESC LIMIT 1), FALSE)
                                   AS paused,
                               COALESCE((SELECT frozen FROM wallet_freeze_events WHERE account_id = :from
                                          ORDER BY id DESC LIMIT 1), FALSE) AS frozen,
                               (SELECT COUNT(*) FROM (SELECT created_at FROM transfers WHERE from_account_id = :from
                                                       ORDER BY id DESC LIMIT :n) latest
                                 WHERE latest.created_at > :velocityAfter) AS recent,
                               (SELECT COALESCE(SUM(amount_paise), 0) FROM ledger_entries
                                 WHERE account_id = :from AND direction = 'DEBIT' AND created_at >= :dayStart)
                                   AS spent_today,
                               f.first_at,
                               CASE WHEN f.first_at > :payeeSince
                                    THEN (SELECT COALESCE(SUM(amount_paise), 0) FROM transfers
                                           WHERE from_account_id = :from AND to_account_id = :to)
                                    ELSE 0 END AS sent_to_payee
                          FROM (SELECT (SELECT created_at FROM transfers
                                         WHERE from_account_id = :from AND to_account_id = :to
                                         ORDER BY id LIMIT 1) AS first_at) f
                        """)
                .param("from", from)
                .param("to", to)
                .param("n", velocityN)
                .param("velocityAfter", utc(velocityAfter))
                .param("dayStart", utc(dayStart))
                .param("payeeSince", utc(payeeSince))
                .query((rs, n) -> {
                    OffsetDateTime first = rs.getObject("first_at", OffsetDateTime.class);
                    return new Inputs(rs.getBoolean("paused"), rs.getBoolean("frozen"), rs.getInt("recent"),
                            rs.getLong("spent_today"), first == null ? null : first.toInstant(),
                            rs.getLong("sent_to_payee"));
                })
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
