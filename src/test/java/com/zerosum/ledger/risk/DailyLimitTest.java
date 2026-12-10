package com.zerosum.ledger.risk;

import com.zerosum.ledger.ApiAuth.TestUser;
import com.zerosum.ledger.MutableClock;
import com.zerosum.ledger.TestcontainersConfiguration;
import com.zerosum.ledger.reconciliation.BusinessDay;
import com.zerosum.ledger.transfer.TransferService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static com.zerosum.ledger.journal.PostingLine.credit;
import static com.zerosum.ledger.journal.PostingLine.debit;
import static com.zerosum.ledger.risk.LimitRules.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 7 item 2: the daily outgoing limit (₹250.00 here). "Spent today" is the sum of the wallet's DEBIT
 * ledger entries since midnight in India: gross outflow, so refunded holds and reversals still count.
 */
@SpringBootTest(properties = {OUTBOX_OFF, EXPIRY_OFF, DAILY_PROP, VELOCITY_PROP, WINDOW_PROP})
@AutoConfigureMockMvc
@Import({TestcontainersConfiguration.class, MutableClock.Config.class})
class DailyLimitTest extends RiskTestSupport {

    @Autowired MutableClock clock;
    @Autowired TransferService transfers;

    @Test
    void upToTheLimitIsAllowedAndOnePaisaMoreIsRefused() throws Exception {
        TestUser alice = user();
        long from = wallet(alice, 100_000);
        long to = wallet(user(), 0);

        sendOk(alice, from, to, 15_000);
        sendOk(alice, from, to, DAILY - 15_000); // exactly at the limit
        String body = sendRefused(alice, from, to, 1, RiskRule.DAILY_LIMIT);

        assertThat(detail(body)).isEqualTo(
                "₹250.00 out of this wallet today already; ₹0.01 more would pass the daily limit of ₹250.00");
        assertThat(balance(to)).isEqualTo(DAILY);
    }

    @Test
    void oneTransferOfOnePaisaOverIsRefused() throws Exception {
        TestUser alice = user();
        long from = wallet(alice, 100_000);
        long to = wallet(user(), 0);

        sendRefused(alice, from, to, DAILY + 1, RiskRule.DAILY_LIMIT);
        sendOk(alice, from, to, DAILY);
    }

    @Test
    void theLimitIsPerWallet() throws Exception {
        TestUser alice = user();
        long first = wallet(alice, 100_000);
        long second = wallet(alice, 100_000);
        long to = wallet(user(), 0);

        sendOk(alice, first, to, DAILY);
        sendOk(alice, second, to, DAILY);
        sendRefused(alice, first, to, 1, RiskRule.DAILY_LIMIT);
    }

    /** The documented trade-off: the limit counts gross outflow, so money that came back doesn't free it up. */
    @Test
    void aFailedHoldsRefundDoesNotFreeUpTheLimit() throws Exception {
        TestUser alice = user();
        long from = wallet(alice, 100_000);
        long to = wallet(user(), 0);

        long hold = holdOk(alice, from, to, 10_000);
        transfers.fail(hold, "cancelled");
        assertThat(balance(from)).isEqualTo(100_000); // the money is back...

        sendRefused(alice, from, to, DAILY - 10_000 + 1, RiskRule.DAILY_LIMIT); // ...but it was spent today
        sendOk(alice, from, to, DAILY - 10_000);
    }

    @Test
    void aReversalCountsAsMoneyOutOfThePayeesWallet() throws Exception {
        TestUser alice = user();
        TestUser bob = user();
        long aliceWallet = wallet(alice, 100_000);
        long bobWallet = wallet(bob, 0);
        long carol = wallet(user(), 0);

        long paid = sendOk(alice, aliceWallet, bobWallet, 20_000);
        transfers.reverse(paid, "refund"); // a NEW transaction debits Bob's wallet ₹200.00, back to Alice
        assertThat(balance(aliceWallet)).isEqualTo(100_000);

        // Alice got her money back, but ₹200.00 still left her wallet today.
        sendRefused(alice, aliceWallet, carol, DAILY - 20_000 + 1, RiskRule.DAILY_LIMIT);
        sendOk(alice, aliceWallet, carol, DAILY - 20_000);

        // And for Bob the reversal itself was money out.
        journal.post("top-up", List.of(debit(cash, 50_000), credit(bobWallet, 50_000)));
        sendRefused(bob, bobWallet, carol, DAILY - 20_000 + 1, RiskRule.DAILY_LIMIT);
        sendOk(bob, bobWallet, carol, DAILY - 20_000);
    }

    @Test
    void backOfficeDebitsCountToo() throws Exception {
        TestUser alice = user();
        long from = wallet(alice, 100_000);
        long to = wallet(user(), 0);

        // A withdrawal posted by the back office: debit the wallet, credit cash.
        journal.post("cash withdrawal", List.of(debit(from, 5_000), credit(cash, 5_000)));

        sendRefused(alice, from, to, DAILY - 5_000 + 1, RiskRule.DAILY_LIMIT);
        sendOk(alice, from, to, DAILY - 5_000);
    }

    /** Days are cut at midnight in India, measured by the injected clock: the last microsecond of a day vs the first. */
    @Test
    void theLimitResetsAtMidnightIndiaTime() throws Exception {
        TestUser alice = user();
        long from = wallet(alice, 100_000);
        long to = wallet(user(), 0);

        Instant now = clock.instant();
        Instant midnight = BusinessDay.startOfDayContaining(now).plus(Duration.ofDays(1));
        clock.advance(Duration.between(now, midnight).minus(1, ChronoUnit.MICROS)); // 23:59:59.999999

        sendOk(alice, from, to, DAILY);
        sendRefused(alice, from, to, 1, RiskRule.DAILY_LIMIT);

        clock.advance(Duration.of(1, ChronoUnit.MICROS)); // 00:00:00.000000, a new day
        sendOk(alice, from, to, DAILY);
        sendRefused(alice, from, to, 1, RiskRule.DAILY_LIMIT);
        assertThat(balance(to)).isEqualTo(2 * DAILY);
    }
}
