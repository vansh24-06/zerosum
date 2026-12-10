package com.zerosum.ledger.risk;

import com.zerosum.ledger.common.Page;
import com.zerosum.ledger.common.Paise;
import com.zerosum.ledger.reconciliation.BusinessDay;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * Pre-transfer risk checks: the rules a transfer must pass before any money moves.
 *
 * <p>{@link #check} runs INSIDE the transfer's transaction, after both wallets are locked, so every number
 * it reads is current: another transfer from the same wallet either committed before we got the lock (and
 * we see it) or waits for ours. A refusal throws {@link RiskRefusedException}; the transfer's transaction
 * rolls back and {@link #recordRefusal} then writes the decision in a transaction of its own.
 */
@Service
@EnableConfigurationProperties(RiskProperties.class)
public class RiskService {

    private final RiskRepository risk;
    private final RiskProperties limits;
    private final Clock clock;

    public RiskService(RiskRepository risk, RiskProperties limits, Clock clock) {
        this.risk = risk;
        this.limits = limits;
        this.clock = clock;
    }

    /**
     * Throws {@link RiskRefusedException} for the first rule (in {@link RiskRule} order) the transfer breaks.
     * Call only with both wallets locked and inside the transfer's transaction.
     */
    public void check(long fromAccountId, long toAccountId, long amountPaise) {
        // Microseconds, as Postgres stores times: with nanoseconds, the driver would ROUND each bound below,
        // and a bound rounded up by a fraction of a microsecond can leave a transfer out of its own window.
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        if (amountPaise > limits.maxTransferPaise()) {
            throw new RiskRefusedException(RiskRule.MAX_AMOUNT, "%s is over the %s limit for one transfer"
                    .formatted(Paise.format(amountPaise), Paise.format(limits.maxTransferPaise())));
        }

        RiskProperties.Velocity velocity = limits.velocity();
        int recent = risk.recentTransfersFrom(fromAccountId, velocity.maxTransfers(), now.minus(velocity.window()));
        if (recent >= velocity.maxTransfers()) {
            throw new RiskRefusedException(RiskRule.VELOCITY, "This wallet already made %d transfers in the last %s"
                    .formatted(recent, humanize(velocity.window())));
        }

        // Every debit since midnight (India), whatever caused it: transfers, holds (even ones later refunded),
        // reversals, back-office postings. Gross outflow, read from the ledger, never from a counter.
        long spentToday = risk.debitsSince(fromAccountId, BusinessDay.startOfDayContaining(now));
        long daily = limits.dailyOutgoingPaise();
        if (amountPaise > daily - spentToday) { // subtraction, not spentToday + amount: can't overflow
            throw new RiskRefusedException(RiskRule.DAILY_LIMIT,
                    "%s out of this wallet today already; %s more would pass the daily limit of %s"
                            .formatted(Paise.format(spentToday), Paise.format(amountPaise), Paise.format(daily)));
        }
    }

    private static String humanize(Duration d) {
        return d.toSeconds() % 60 == 0 ? d.toMinutes() + " min" : d.toSeconds() + " s";
    }

    /**
     * Records a refusal. Call AFTER the refused transfer's transaction has rolled back, outside any
     * transaction: this then starts its own, so the row survives the rollback and no locks are held.
     */
    @Transactional
    public RiskDecision recordRefusal(Long userId, long fromAccountId, long toAccountId, long amountPaise,
                                      String idempotencyKey, RiskRefusedException refusal) {
        long id = risk.insertDecision(userId, fromAccountId, toAccountId, amountPaise, idempotencyKey,
                refusal.rule(), refusal.getMessage(), clock.instant());
        return risk.decisions(id + 1, 1).getFirst();
    }

    /** Refusals newest first, a page at a time. */
    @Transactional(readOnly = true)
    public Page<RiskDecision, Long> decisions(Long cursor, int limit) {
        return Page.of(risk.decisions(cursor, limit + 1), limit, RiskDecision::id);
    }
}
