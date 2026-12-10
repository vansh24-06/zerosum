package com.zerosum.ledger.journal;

import com.zerosum.ledger.common.Direction;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.List;

/**
 * Insert-only access to ledger_transactions / ledger_entries. There is deliberately no update or delete.
 *
 * <p>{@code created_at} comes from the injected {@link Clock}, not Postgres' {@code now()}: the risk rules
 * ("money out today") compare it with the clock's "now", so both must come from the same clock, also in
 * tests that move the clock by hand. In production the clock is the system clock.
 */
@Repository
public class JournalRepository {

    static final RowMapper<LedgerTransaction.Entry> ENTRY_MAPPER = (rs, rowNum) -> new LedgerTransaction.Entry(
            rs.getLong("id"),
            rs.getLong("transaction_id"),
            rs.getLong("account_id"),
            Direction.valueOf(rs.getString("direction")),
            rs.getLong("amount_paise"),
            rs.getObject("created_at", OffsetDateTime.class));

    private static final String ENTRY_COLUMNS = "id, transaction_id, account_id, direction, amount_paise, created_at";

    private final JdbcClient jdbc;
    private final Clock clock;

    public JournalRepository(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** Now, as Postgres will store it: it keeps microseconds (and would round extra digits). */
    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
    }

    public record TxnRow(long id, String description, OffsetDateTime createdAt) {
    }

    public TxnRow insertTransaction(String description) {
        return jdbc.sql("""
                        INSERT INTO ledger_transactions (description, created_at) VALUES (:description, :now)
                        RETURNING id, description, created_at
                        """)
                .param("description", description)
                .param("now", now())
                .query((rs, n) -> new TxnRow(rs.getLong("id"), rs.getString("description"),
                        rs.getObject("created_at", OffsetDateTime.class)))
                .single();
    }

    public LedgerTransaction.Entry insertEntry(long transactionId, PostingLine line) {
        return jdbc.sql("""
                        INSERT INTO ledger_entries (transaction_id, account_id, direction, amount_paise, created_at)
                        VALUES (:txnId, :accountId, :direction, :amount, :now)
                        RETURNING %s
                        """.formatted(ENTRY_COLUMNS))
                .param("txnId", transactionId)
                .param("accountId", line.accountId())
                .param("direction", line.direction().name())
                .param("amount", line.amountPaise())
                .param("now", now())
                .query(ENTRY_MAPPER)
                .single();
    }

    public int countExistingAccounts(Collection<Long> accountIds) {
        return jdbc.sql("SELECT COUNT(*) FROM accounts WHERE id IN (:ids)")
                .param("ids", accountIds)
                .query(Integer.class)
                .single();
    }

    public List<LedgerTransaction.Entry> entriesForAccount(long accountId) {
        return jdbc.sql("SELECT " + ENTRY_COLUMNS + " FROM ledger_entries WHERE account_id = :id ORDER BY id")
                .param("id", accountId)
                .query(ENTRY_MAPPER)
                .list();
    }

    /**
     * Keyset page, newest first: up to {@code limit} entries with id below {@code beforeId} (all, if null),
     * each with its transaction's description. Walks idx_ledger_entries_account (account_id, id) backwards
     * from the cursor, so page 1,000 costs the same as page 1: there is no OFFSET to count past. The join is
     * one primary-key lookup per returned row.
     */
    public List<StatementEntry> statementPage(long accountId, Long beforeId, int limit) {
        return jdbc.sql("""
                        SELECT e.id, e.transaction_id, e.account_id, e.direction, e.amount_paise, e.created_at,
                               t.description
                          FROM ledger_entries e
                          JOIN ledger_transactions t ON t.id = e.transaction_id
                         WHERE e.account_id = :id
                           AND e.id < :before
                         ORDER BY e.id DESC
                         LIMIT :limit
                        """)
                .param("id", accountId)
                .param("before", beforeId == null ? Long.MAX_VALUE : beforeId)
                .param("limit", limit)
                .query((rs, n) -> new StatementEntry(rs.getLong("id"), rs.getLong("transaction_id"),
                        rs.getLong("account_id"), Direction.valueOf(rs.getString("direction")),
                        rs.getLong("amount_paise"), rs.getObject("created_at", OffsetDateTime.class),
                        rs.getString("description")))
                .list();
    }
}
