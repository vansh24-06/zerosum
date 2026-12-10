package com.zerosum.ledger.reconciliation;

import java.time.LocalDate;
import java.time.OffsetDateTime;

/** One reconciled day, as listed by {@code GET /reconciliations}: counts only. The details are at /{date}. */
public record ReconciliationSummary(LocalDate businessDate, String fileName, int ledgerCount, int fileCount,
                                    int matchCount, int exceptionCount, int runCount, OffsetDateTime lastRunAt) {
}
