package com.minipay.ledger.transfer;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.Optional;

@Repository
public class TransferRepository {

    private static final RowMapper<Transfer> ROW_MAPPER = (rs, rowNum) -> new Transfer(
            rs.getLong("id"),
            rs.getString("idempotency_key"),
            rs.getLong("from_account_id"),
            rs.getLong("to_account_id"),
            rs.getLong("amount_paise"),
            rs.getString("description"),
            rs.getLong("ledger_transaction_id"),
            rs.getObject("created_at", OffsetDateTime.class));

    private static final String COLUMNS = "id, idempotency_key, from_account_id, to_account_id, amount_paise, "
            + "description, ledger_transaction_id, created_at";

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

    public Transfer insert(String key, TransferCommand cmd, long ledgerTransactionId) {
        return jdbc.sql("""
                        INSERT INTO transfers (idempotency_key, from_account_id, to_account_id, amount_paise,
                                               description, ledger_transaction_id)
                        VALUES (:key, :from, :to, :amount, :description, :txnId)
                        RETURNING %s
                        """.formatted(COLUMNS))
                .param("key", key)
                .param("from", cmd.fromAccountId())
                .param("to", cmd.toAccountId())
                .param("amount", cmd.amountPaise())
                .param("description", cmd.description())
                .param("txnId", ledgerTransactionId)
                .query(ROW_MAPPER)
                .single();
    }

    public Optional<Transfer> findByKey(String key) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM transfers WHERE idempotency_key = :key")
                .param("key", key)
                .query(ROW_MAPPER)
                .optional();
    }

    public Optional<Transfer> findById(long id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM transfers WHERE id = :id")
                .param("id", id)
                .query(ROW_MAPPER)
                .optional();
    }
}
