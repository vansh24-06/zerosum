package com.minipay.ledger.reconciliation;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The comparison itself: no database, no files. Every ledger item and every file line lands in the result. */
public final class Reconciler {

    private Reconciler() {
    }

    public record Match(String reference, long transferEventId, int fileLine, long amountPaise) {
    }

    /** Fields for the side that is absent are null. */
    public record Mismatch(ExceptionType type, String reference, Long transferEventId, Integer fileLine,
                           Long ledgerAmountPaise, Long fileAmountPaise) {
    }

    public record Result(List<Match> matches, List<Mismatch> exceptions) {
    }

    public static Result compare(List<LedgerItem> ledger, List<SettlementFile.Line> file) {
        Map<String, LedgerItem> unseen = new LinkedHashMap<>();
        for (LedgerItem item : ledger) {
            if (unseen.put(item.reference(), item) != null) {
                throw new IllegalStateException("Ledger has two settlements for " + item.reference());
            }
        }
        Map<String, List<SettlementFile.Line>> byReference = new LinkedHashMap<>();
        file.forEach(line -> byReference.computeIfAbsent(line.reference(), r -> new ArrayList<>()).add(line));

        List<Match> matches = new ArrayList<>();
        List<Mismatch> exceptions = new ArrayList<>();
        byReference.forEach((reference, lines) -> {
            LedgerItem item = unseen.remove(reference);
            Long eventId = item == null ? null : item.transferEventId();
            Long ledgerAmount = item == null ? null : item.amountPaise();
            // With duplicates, prefer the line that agrees with the ledger, wherever it is in the file.
            SettlementFile.Line chosen = lines.stream()
                    .filter(l -> item != null && l.amountPaise() == item.amountPaise())
                    .findFirst()
                    .orElse(lines.getFirst());

            for (SettlementFile.Line line : lines) {
                if (line == chosen && item != null && line.amountPaise() == item.amountPaise()) {
                    matches.add(new Match(reference, item.transferEventId(), line.number(), line.amountPaise()));
                    continue;
                }
                ExceptionType type = line != chosen ? ExceptionType.DUPLICATE_IN_FILE
                        : item == null ? ExceptionType.MISSING_IN_LEDGER
                        : ExceptionType.AMOUNT_MISMATCH;
                exceptions.add(new Mismatch(type, reference, eventId, line.number(), ledgerAmount,
                        line.amountPaise()));
            }
        });
        unseen.values().forEach(item -> exceptions.add(new Mismatch(ExceptionType.MISSING_IN_FILE,
                item.reference(), item.transferEventId(), null, item.amountPaise(), null)));
        return new Result(matches, exceptions);
    }
}
