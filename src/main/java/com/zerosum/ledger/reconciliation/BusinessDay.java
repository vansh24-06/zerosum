package com.zerosum.ledger.reconciliation;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;

/**
 * Both sides must cut days at the same instant: midnight in India, wherever the server runs. The risk
 * engine's daily limit uses the same cut.
 */
public final class BusinessDay {

    public static final String ZONE_NAME = "Asia/Kolkata";
    private static final ZoneId ZONE = ZoneId.of(ZONE_NAME);

    private BusinessDay() {
    }

    static LocalDate today() {
        return LocalDate.now(ZONE);
    }

    static OffsetDateTime start(LocalDate date) {
        return date.atStartOfDay(ZONE).toOffsetDateTime();
    }

    /** Midnight in India at the start of the day that contains {@code at}. */
    public static Instant startOfDayContaining(Instant at) {
        return LocalDate.ofInstant(at, ZONE).atStartOfDay(ZONE).toInstant();
    }

    static void requireNotFuture(LocalDate date) {
        if (date.isAfter(today())) {
            throw new BadSettlementFileException(date + " is in the future");
        }
    }
}
