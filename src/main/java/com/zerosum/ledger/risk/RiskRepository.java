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
