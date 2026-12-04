package com.zerosum.ledger.reconciliation;

import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * Plays the other bank: writes a day's file from the ledger, with deliberate errors. The same ledger,
 * counts and seed always give the same file.
 */
@Component
public class SettlementFileGenerator {

    private final ReconciliationRepository repository;
    private final SettlementFileStore store;

    public SettlementFileGenerator(ReconciliationRepository repository, SettlementFileStore store) {
        this.repository = repository;
        this.store = store;
    }

    /**
     * How many errors of each kind to inject.
     *
     * @param missingInFile   settlements left out
     * @param missingInLedger invented settlements
     */
    public record Errors(int missingInFile, int missingInLedger, int wrongAmounts, int duplicates) {
        public static final Errors NONE = new Errors(0, 0, 0, 0);
    }

    /** Which references got which error. */
    public record Generated(String fileName, int lines, List<String> missingInFile, List<String> missingInLedger,
                            List<String> wrongAmounts, List<String> duplicates) {
    }

    public Generated generate(LocalDate date, Errors errors, long seed) {
        BusinessDay.requireNotFuture(date);
        List<LedgerItem> items = new ArrayList<>(repository.settledOn(date));
        if (errors.missingInFile() < 0 || errors.wrongAmounts() < 0 || errors.duplicates() < 0
                || errors.missingInLedger() < 0 || errors.missingInLedger() > 1_000
                || (long) errors.missingInFile() + errors.wrongAmounts() + errors.duplicates() > items.size()) {
            throw new BadSettlementFileException(
                    "Cannot inject these errors: " + items.size() + " settlements on " + date);
        }
        Random random = new Random(seed);
        Collections.shuffle(items, random);

        // Each settlement gets at most one error, so every injected error is its own exception.
        int wrongFrom = errors.missingInFile();
        int duplicateFrom = wrongFrom + errors.wrongAmounts();
        int cleanFrom = duplicateFrom + errors.duplicates();
        List<LedgerItem> missing = items.subList(0, wrongFrom);
        List<LedgerItem> wrong = items.subList(wrongFrom, duplicateFrom);
        List<LedgerItem> duplicated = items.subList(duplicateFrom, cleanFrom);

        List<SettlementFile.Row> rows = new ArrayList<>();
        wrong.forEach(i -> rows.add(new SettlementFile.Row(i.reference(), i.amountPaise() + 1 + random.nextInt(100))));
        items.subList(duplicateFrom, items.size()).forEach(i -> rows.add(row(i)));
        duplicated.forEach(i -> rows.add(row(i)));
        List<String> invented = new ArrayList<>();
        for (int i = 1; i <= errors.missingInLedger(); i++) {
            String reference = "UNKNOWN-" + date + "-" + i;
            invented.add(reference);
            rows.add(new SettlementFile.Row(reference, 1 + random.nextInt(100_000)));
        }
        Collections.shuffle(rows, random);
        store.write(date, SettlementFile.write(date, rows));
        return new Generated(SettlementFile.fileName(date), rows.size(), references(missing), invented,
                references(wrong), references(duplicated));
    }

    private static SettlementFile.Row row(LedgerItem item) {
        return new SettlementFile.Row(item.reference(), item.amountPaise());
    }

    private static List<String> references(List<LedgerItem> items) {
        return items.stream().map(LedgerItem::reference).toList();
    }
}
