package com.zerosum.ledger.transfer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.List;

/**
 * Gives back holds nobody settled in time. Each hold is released in its own transaction, by
 * {@link TransferService#expireHold}, so one bad hold can't block the rest, and several app instances
 * (or a manual run) can do this at once: the transfer's row lock lets exactly one of them release it.
 */
@Component
public class HoldExpiry {

    private static final Logger log = LoggerFactory.getLogger(HoldExpiry.class);
    private static final int BATCH = 100;

    private final TransferRepository transfers;
    private final TransferService service;
    private final Clock clock;

    public HoldExpiry(TransferRepository transfers, TransferService service, Clock clock) {
        this.transfers = transfers;
        this.service = service;
        this.clock = clock;
    }

    /** Releases every hold that is due now. Returns how many THIS call released. */
    public int releaseExpired() {
        int total = 0;
        while (!Thread.currentThread().isInterrupted()) {
            List<Long> due = transfers.expiredHolds(clock.instant(), BATCH);
            int released = 0;
            for (long id : due) {
                try {
                    if (service.expireHold(id)) {
                        released++;
                    }
                } catch (RuntimeException e) {
                    log.warn("Could not release expired hold on transfer {}, will retry next run", id, e);
                }
            }
            total += released;
            // Stop when nothing is due, or when nothing could be released (don't spin on a failing hold).
            if (due.size() < BATCH || released == 0) {
                break;
            }
        }
        if (total > 0) {
            log.info("Released {} expired holds", total);
        }
        return total;
    }
}
