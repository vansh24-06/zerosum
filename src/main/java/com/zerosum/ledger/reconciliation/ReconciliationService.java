package com.zerosum.ledger.reconciliation;

import com.zerosum.ledger.common.NotFoundException;
import com.zerosum.ledger.common.Page;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;

/** Compares one day's ledger with its settlement file. Never changes the ledger: people resolve exceptions. */
@Service
public class ReconciliationService {

    private final ReconciliationRepository repository;
    private final SettlementFileStore store;

    public ReconciliationService(ReconciliationRepository repository, SettlementFileStore store) {
        this.repository = repository;
        this.store = store;
    }

    /**
     * Safe to rerun: the day's results are replaced in ONE transaction, so a failed rerun leaves the
     * previous results in place. Lock first, then read the file and ledger: otherwise a slow run could
     * overwrite a newer result with stale data.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ReconciliationReport run(LocalDate date) {
        BusinessDay.requireNotFuture(date);
        repository.lockDay(date);
        byte[] bytes = store.read(date);
        List<SettlementFile.Line> file = SettlementFile.parse(date, new String(bytes, StandardCharsets.UTF_8));
        List<LedgerItem> ledger = repository.settledOn(date);
        repository.replace(date, SettlementFile.fileName(date), sha256(bytes), ledger.size(), file.size(),
                Reconciler.compare(ledger, file));
        return get(date);
    }

    /** REPEATABLE READ: three queries, one snapshot, so a rerun in between cannot mix old and new results. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ReconciliationReport report(LocalDate date) {
        return get(date);
    }

    /** Reconciled days, newest first: the first item is the latest result. */
    @Transactional(readOnly = true)
    public Page<ReconciliationSummary, LocalDate> list(LocalDate cursor, int limit) {
        return Page.of(repository.page(cursor, limit + 1), limit, ReconciliationSummary::businessDate);
    }

    private ReconciliationReport get(LocalDate date) {
        return repository.find(date)
                .orElseThrow(() -> new NotFoundException("No reconciliation for " + date));
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
