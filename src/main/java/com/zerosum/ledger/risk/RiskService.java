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
import java.util.Optional;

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
    private final KillSwitchRepository switches;
    private final RiskProperties limits;
    private final Clock clock;

    public RiskService(RiskRepository risk, KillSwitchRepository switches, RiskProperties limits, Clock clock) {
        this.risk = risk;
        this.switches = switches;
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

        // Kill switches first. The admin's reason is internal (it may name a fraud case), so the customer
        // gets a generic message; the reason stays in the switch's own audit row.
        if (switches.latestPause().map(SwitchEvent::on).orElse(false)) {
            throw new RiskRefusedException(RiskRule.TRANSFERS_PAUSED,
                    "Transfers are paused for now. Please try again later");
        }
        // Exact: a freeze takes this wallet's lock, which we hold, so it committed before we locked or waits.
        if (switches.latestFreeze(fromAccountId).map(SwitchEvent::on).orElse(false)) {
            throw new RiskRefusedException(RiskRule.WALLET_FROZEN,
                    "This wallet is frozen: no money can leave it. Please contact support");
        }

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

        // Cooling-off: the window opens with the FIRST transfer that went through (a refused attempt creates no
        // transfer, so it starts nothing) and lasts newPayee.period. Until it closes, the total is capped.
        RiskProperties.NewPayee newPayee = limits.newPayee();
        Optional<Instant> windowEnds = risk.firstTransferAt(fromAccountId, toAccountId)
                .map(first -> first.plus(newPayee.period()));
        if (windowEnds.isEmpty() || now.isBefore(windowEnds.get())) {
            long sentSoFar = windowEnds.isEmpty() ? 0 : risk.sentTo(fromAccountId, toAccountId);
            if (amountPaise > newPayee.capPaise() - sentSoFar) {
                throw new RiskRefusedException(RiskRule.NEW_PAYEE_CAP,
                        "New payee: at most %s in all for the first %s; %s sent so far%s".formatted(
                                Paise.format(newPayee.capPaise()), humanize(newPayee.period()),
                                Paise.format(sentSoFar), windowEnds.map(e -> ", limit lifts at " + e).orElse("")));
            }
        }
    }

    private static String humanize(Duration d) {
        if (d.toSeconds() % 3600 == 0) {
            return d.toHours() + " h";
        }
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
