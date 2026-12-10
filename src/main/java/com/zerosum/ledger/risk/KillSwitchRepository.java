package com.zerosum.ledger.risk;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import static com.zerosum.ledger.risk.RiskRepository.utc;

/** Insert-only access to the kill-switch events. The current state of a switch is its latest event. */
@Repository
public class KillSwitchRepository {

    private static final RowMapper<SwitchEvent> FREEZE_MAPPER = (rs, n) -> new SwitchEvent(rs.getLong("id"),
            rs.getLong("account_id"), rs.getBoolean("frozen"), rs.getLong("admin_user_id"), rs.getString("reason"),
            rs.getObject("created_at", OffsetDateTime.class));

    private static final RowMapper<SwitchEvent> PAUSE_MAPPER = (rs, n) -> new SwitchEvent(rs.getLong("id"),
            null, rs.getBoolean("paused"), rs.getLong("admin_user_id"), rs.getString("reason"),
            rs.getObject("created_at", OffsetDateTime.class));

    /** Any constant: the key of the advisory lock that makes pause/resume changes take turns. */
    private static final long PAUSE_LOCK_KEY = 0x5A45524F53554DL; // "ZEROSUM"

    private final JdbcClient jdbc;

    public KillSwitchRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** The wallet's latest freeze event; empty if it was never frozen. */
    public Optional<SwitchEvent> latestFreeze(long accountId) {
        return jdbc.sql("SELECT * FROM wallet_freeze_events WHERE account_id = :a ORDER BY id DESC LIMIT 1")
                .param("a", accountId)
                .query(FREEZE_MAPPER)
                .optional();
    }

    public SwitchEvent insertFreeze(long accountId, boolean frozen, long adminUserId, String reason, Instant at) {
        return jdbc.sql("""
                        INSERT INTO wallet_freeze_events (account_id, frozen, admin_user_id, reason, created_at)
                        VALUES (:a, :frozen, :admin, :reason, :at)
                        RETURNING *
                        """)
                .param("a", accountId)
                .param("frozen", frozen)
                .param("admin", adminUserId)
                .param("reason", reason)
                .param("at", utc(at))
                .query(FREEZE_MAPPER)
                .single();
    }

    /** Wallets whose latest event is a freeze, with that event, newest first. */
    public List<SwitchEvent> frozenWallets() {
        return jdbc.sql("""
                        SELECT * FROM (SELECT DISTINCT ON (account_id) *
                                         FROM wallet_freeze_events
                                        ORDER BY account_id, id DESC) latest
                         WHERE latest.frozen
                         ORDER BY latest.id DESC
                        """)
                .query(FREEZE_MAPPER)
                .list();
    }

    /** The latest pause/resume; empty if transfers were never paused. */
    public Optional<SwitchEvent> latestPause() {
        return jdbc.sql("SELECT * FROM transfer_switch_events ORDER BY id DESC LIMIT 1")
                .query(PAUSE_MAPPER)
                .optional();
    }

    public SwitchEvent insertPause(boolean paused, long adminUserId, String reason, Instant at) {
        return jdbc.sql("""
                        INSERT INTO transfer_switch_events (paused, admin_user_id, reason, created_at)
                        VALUES (:paused, :admin, :reason, :at)
                        RETURNING *
                        """)
                .param("paused", paused)
                .param("admin", adminUserId)
                .param("reason", reason)
                .param("at", utc(at))
                .query(PAUSE_MAPPER)
                .single();
    }

    /**
     * Until this transaction ends, other pause/resume changes wait. There is no row to lock for "all transfers",
     * so this takes a Postgres advisory lock: a named lock that guards nothing but our own agreement to take it.
     */
    public void lockPauseSwitch() {
        // pg_advisory_xact_lock returns void; select a constant so there is a value to read.
        jdbc.sql("SELECT 1 FROM (SELECT pg_advisory_xact_lock(:key)) locked")
                .param("key", PAUSE_LOCK_KEY).query(Integer.class).single();
    }
}
