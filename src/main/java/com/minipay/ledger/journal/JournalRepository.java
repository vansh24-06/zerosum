package com.minipay.ledger.journal;

import com.minipay.ledger.common.Direction;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;

/** Insert-only access to ledger_transactions / ledger_entries. There is deliberately no update or delete. */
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

    public JournalRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record TxnRow(long id, String description, OffsetDateTime createdAt) {
    }

    public TxnRow insertTransaction(String description) {
        return jdbc.sql("""
                        INSERT INTO ledger_transactions (description) VALUES (:description)
                        RETURNING id, description, created_at
                        """)
                .param("description", description)
                .query((rs, n) -> new TxnRow(rs.getLong("id"), rs.getString("description"),
                        rs.getObject("created_at", OffsetDateTime.class)))
                .single();
    }

    public LedgerTransaction.Entry insertEntry(long transactionId, PostingLine line) {
        return jdbc.sql("""
                        INSERT INTO ledger_entries (transaction_id, account_id, direction, amount_paise)
                        VALUES (:txnId, :accountId, :direction, :amount)
                        RETURNING %s
                        """.formatted(ENTRY_COLUMNS))
                .param("txnId", transactionId)
                .param("accountId", line.accountId())
                .param("direction", line.direction().name())
                .param("amount", line.amountPaise())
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
}
