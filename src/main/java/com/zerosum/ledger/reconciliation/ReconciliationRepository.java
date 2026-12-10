package com.zerosum.ledger.reconciliation;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Types;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public class ReconciliationRepository {

    /** First half of the advisory lock key, so other uses of advisory locks cannot collide with ours. */
    private static final int LOCK_NAMESPACE = 5;

    private final JdbcClient jdbc;

    public ReconciliationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Transfers that reached COMPLETED or REVERSED that day. Holds are not settlements, so PENDING and
     * FAILED are left out. A transfer reversed the same day is two settlements.
     */
    public List<LedgerItem> settledOn(LocalDate date) {
        return jdbc.sql("""
                        SELECT 'T' || e.transfer_id ||
                                   CASE e.to_status WHEN 'COMPLETED' THEN '-PAYMENT' ELSE '-REVERSAL' END AS reference,
                               e.id AS event_id,
                               (SELECT SUM(l.amount_paise) FROM ledger_entries l
                                 WHERE l.transaction_id = e.ledger_transaction_id AND l.direction = 'DEBIT') AS amount
                          FROM transfer_events e
                         WHERE e.to_status IN ('COMPLETED', 'REVERSED')
                           AND e.created_at >= :start AND e.created_at < :end
                         ORDER BY e.id
                        """)
                .param("start", BusinessDay.start(date))
                .param("end", BusinessDay.start(date.plusDays(1)))
                .query((rs, n) -> new LedgerItem(rs.getString("reference"), rs.getLong("event_id"),
                        rs.getLong("amount")))
                .list();
    }

    /** Waits for any other run of the same day. Released when the transaction ends, even by a crash. */
    public void lockDay(LocalDate date) {
        jdbc.sql("SELECT pg_advisory_xact_lock(:namespace, :day)")
                .param("namespace", LOCK_NAMESPACE)
                .param("day", Math.toIntExact(date.toEpochDay()))
                .query((rs, n) -> 0)
                .list();
    }

    /** Replaces everything recorded for the day. The caller holds the day's lock, in a transaction. */
    public void replace(LocalDate date, String fileName, String sha256, int ledgerCount, int fileCount,
                        Reconciler.Result result) {
        jdbc.sql("DELETE FROM reconciliation_matches WHERE business_date = :date").param("date", date).update();
        jdbc.sql("DELETE FROM reconciliation_exceptions WHERE business_date = :date").param("date", date).update();
        jdbc.sql("""
                        INSERT INTO reconciliation_runs (business_date, file_name, file_sha256, ledger_count, file_count)
                        VALUES (:date, :name, :sha, :ledger, :file)
                        ON CONFLICT (business_date) DO UPDATE
                           SET file_name = excluded.file_name, file_sha256 = excluded.file_sha256,
                               ledger_count = excluded.ledger_count, file_count = excluded.file_count,
                               run_count = reconciliation_runs.run_count + 1, last_run_at = now()
                        """)
                .param("date", date)
                .param("name", fileName)
                .param("sha", sha256)
                .param("ledger", ledgerCount)
                .param("file", fileCount)
                .update();
        for (Reconciler.Match m : result.matches()) {
            jdbc.sql("""
                            INSERT INTO reconciliation_matches
                                (business_date, reference, transfer_event_id, file_line, amount_paise)
                            VALUES (?, ?, ?, ?, ?)
                            """)
                    .params(date, m.reference(), m.transferEventId(), m.fileLine(), m.amountPaise())
                    .update();
        }
        for (Reconciler.Mismatch e : result.exceptions()) {
            jdbc.sql("""
                            INSERT INTO reconciliation_exceptions (business_date, type, reference, transfer_event_id,
                                                                   file_line, ledger_amount_paise, file_amount_paise)
                            VALUES (:date, :type, :reference, :eventId, :line, :ledgerAmount, :fileAmount)
                            """)
                    .param("date", date)
                    .param("type", e.type().name())
                    .param("reference", e.reference())
                    .param("eventId", e.transferEventId(), Types.BIGINT)
                    .param("line", e.fileLine(), Types.INTEGER)
                    .param("ledgerAmount", e.ledgerAmountPaise(), Types.BIGINT)
                    .param("fileAmount", e.fileAmountPaise(), Types.BIGINT)
                    .update();
        }
    }

    /** Keyset page of reconciled days, newest first: days before {@code beforeDate} (all, if null). */
    public List<ReconciliationSummary> page(LocalDate beforeDate, int limit) {
        var query = jdbc.sql("""
                        SELECT r.*,
                               (SELECT COUNT(*) FROM reconciliation_matches m
                                 WHERE m.business_date = r.business_date) AS match_count,
                               (SELECT COUNT(*) FROM reconciliation_exceptions x
                                 WHERE x.business_date = r.business_date) AS exception_count
                          FROM reconciliation_runs r
                         %s
                         ORDER BY r.business_date DESC
                         LIMIT :limit
                        """.formatted(beforeDate == null ? "" : "WHERE r.business_date < :before"))
                .param("limit", limit);
        if (beforeDate != null) {
            query = query.param("before", beforeDate);
        }
        return query.query((rs, n) -> new ReconciliationSummary(rs.getObject("business_date", LocalDate.class),
                        rs.getString("file_name"), rs.getInt("ledger_count"), rs.getInt("file_count"),
                        rs.getInt("match_count"), rs.getInt("exception_count"), rs.getInt("run_count"),
                        rs.getObject("last_run_at", OffsetDateTime.class)))
                .list();
    }

    public Optional<ReconciliationReport> find(LocalDate date) {
        return jdbc.sql("SELECT * FROM reconciliation_runs WHERE business_date = :date")
                .param("date", date)
                .query((rs, n) -> new ReconciliationReport(date, rs.getString("file_name"),
                        rs.getString("file_sha256"), rs.getInt("ledger_count"), rs.getInt("file_count"),
                        rs.getInt("run_count"), rs.getObject("last_run_at", OffsetDateTime.class),
                        List.of(), List.of()))
                .optional()
                .map(r -> new ReconciliationReport(date, r.fileName(), r.fileSha256(), r.ledgerCount(),
                        r.fileCount(), r.runCount(), r.lastRunAt(), matches(date), exceptions(date)));
    }

    private List<Reconciler.Match> matches(LocalDate date) {
        return jdbc.sql("SELECT * FROM reconciliation_matches WHERE business_date = :date ORDER BY id")
                .param("date", date)
                .query((rs, n) -> new Reconciler.Match(rs.getString("reference"), rs.getLong("transfer_event_id"),
                        rs.getInt("file_line"), rs.getLong("amount_paise")))
                .list();
    }

    private List<Reconciler.Mismatch> exceptions(LocalDate date) {
        return jdbc.sql("SELECT * FROM reconciliation_exceptions WHERE business_date = :date ORDER BY id")
                .param("date", date)
                .query((rs, n) -> new Reconciler.Mismatch(ExceptionType.valueOf(rs.getString("type")),
                        rs.getString("reference"), rs.getObject("transfer_event_id", Long.class),
                        rs.getObject("file_line", Integer.class), rs.getObject("ledger_amount_paise", Long.class),
                        rs.getObject("file_amount_paise", Long.class)))
                .list();
    }
}
