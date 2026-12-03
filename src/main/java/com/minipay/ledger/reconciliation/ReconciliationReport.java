package com.minipay.ledger.reconciliation;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

/** The current result for a day. */
public record ReconciliationReport(LocalDate businessDate, String fileName, String fileSha256, int ledgerCount,
                                   int fileCount, int runCount, OffsetDateTime lastRunAt,
                                   List<Reconciler.Match> matches, List<Reconciler.Mismatch> exceptions) {
}
