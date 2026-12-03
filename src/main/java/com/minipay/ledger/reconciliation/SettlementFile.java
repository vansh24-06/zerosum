package com.minipay.ledger.reconciliation;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

/**
 * The CSV format. The trailer (line count and total) exposes a truncated file, which would otherwise
 * look like many missing transactions. A bad file is rejected whole, never half-read.
 * <pre>
 * reference,settlement_date,amount_paise
 * T42-PAYMENT,2026-12-03,25000
 * TRAILER,1,25000
 * </pre>
 */
public final class SettlementFile {

    private static final String HEADER = "reference,settlement_date,amount_paise";
    private static final String TRAILER = "TRAILER";

    private SettlementFile() {
    }

    /** @param number line number in the file, so a person can find it */
    public record Line(int number, String reference, long amountPaise) {
    }

    /** A line to be written. */
    public record Row(String reference, long amountPaise) {
    }

    public static String fileName(LocalDate date) {
        return "settlement-" + date + ".csv";
    }

    public static String write(LocalDate date, List<Row> rows) {
        StringBuilder csv = new StringBuilder(HEADER).append('\n');
        long total = 0;
        for (Row row : rows) {
            csv.append("%s,%s,%d\n".formatted(row.reference(), date, row.amountPaise()));
            total = Math.addExact(total, row.amountPaise());
        }
        return csv.append("%s,%d,%d\n".formatted(TRAILER, rows.size(), total)).toString();
    }

    public static List<Line> parse(LocalDate date, String csv) {
        List<String> raw = csv.lines().toList();
        if (raw.size() < 2 || !raw.getFirst().equals(HEADER)) {
            throw new BadSettlementFileException("Settlement file must have the header '" + HEADER + "' and a trailer");
        }
        List<Line> lines = new ArrayList<>();
        long total = 0;
        for (int i = 1; i < raw.size() - 1; i++) {
            int number = i + 1;
            String[] f = fields(raw.get(i), number);
            try {
                long amount = Long.parseLong(f[2]);
                if (f[0].isBlank() || amount <= 0 || !LocalDate.parse(f[1]).equals(date)) {
                    throw bad(number);
                }
                total = Math.addExact(total, amount);
                lines.add(new Line(number, f[0], amount));
            } catch (NumberFormatException | DateTimeParseException | ArithmeticException e) {
                throw bad(number);
            }
        }
        String[] trailer = fields(raw.getLast(), raw.size());
        if (!trailer[0].equals(TRAILER) || !trailer[1].equals(String.valueOf(lines.size()))
                || !trailer[2].equals(String.valueOf(total))) {
            throw new BadSettlementFileException("Settlement file is incomplete: trailer does not match its lines");
        }
        return lines;
    }

    private static String[] fields(String line, int number) {
        String[] f = line.split(",", -1);
        if (f.length != 3) {
            throw bad(number);
        }
        return f;
    }

    private static BadSettlementFileException bad(int number) {
        return new BadSettlementFileException("Settlement file line " + number + " is invalid");
    }
}
