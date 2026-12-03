package com.minipay.ledger.reconciliation;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;

/** Both sides must cut days at the same instant: midnight in India, wherever the server runs. */
final class BusinessDay {

    static final String ZONE_NAME = "Asia/Kolkata";
    private static final ZoneId ZONE = ZoneId.of(ZONE_NAME);

    private BusinessDay() {
    }

    static LocalDate today() {
        return LocalDate.now(ZONE);
    }

    static OffsetDateTime start(LocalDate date) {
        return date.atStartOfDay(ZONE).toOffsetDateTime();
    }

    static void requireNotFuture(LocalDate date) {
        if (date.isAfter(today())) {
            throw new BadSettlementFileException(date + " is in the future");
        }
    }
}
