package com.zerosum.ledger.risk;

import com.zerosum.ledger.ApiAuth.TestUser;
import com.zerosum.ledger.MutableClock;
import com.zerosum.ledger.TestcontainersConfiguration;
import com.zerosum.ledger.transfer.TransferService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;

import java.time.Duration;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 7 item 3: cooling-off. For 24 h after a wallet's first transfer to a payee, it may send that payee
 * at most ₹5,000.00 in all. Time is the injected test clock, moved by hand to the exact edge of the window.
 */
@SpringBootTest(properties = {"ledger.outbox.enabled=false", "ledger.transfers.hold-expiry.enabled=false",
        "ledger.risk.new-payee.cap-paise=500000", "ledger.risk.new-payee.period=24h"})
@AutoConfigureMockMvc
@Import({TestcontainersConfiguration.class, MutableClock.Config.class})
class CoolingOffTest extends RiskTestSupport {

    static final long CAP = 500_000;
    static final Duration PERIOD = Duration.ofHours(24);

    @Autowired MutableClock clock;
    @Autowired TransferService transfers;

    @Test
    void aFirstTransferUpToTheCapIsAllowedAndOnePaisaMoreIsRefused() throws Exception {
        TestUser alice = user();
        long from = wallet(alice, 2_000_000);
        long to = wallet(user(), 0);

        sendRefused(alice, from, to, CAP + 1, RiskRule.NEW_PAYEE_CAP);
        sendOk(alice, from, to, CAP);
        String body = sendRefused(alice, from, to, 1, RiskRule.NEW_PAYEE_CAP);

        assertThat(detail(body)).startsWith(
                "New payee: at most ₹5000.00 in all for the first 24 h; ₹5000.00 sent so far, limit lifts at ");
    }

    @Test
    void theCapIsOnTheTotalNotEachTransfer() throws Exception {
        TestUser alice = user();
        long from = wallet(alice, 2_000_000);
        long to = wallet(user(), 0);

        sendOk(alice, from, to, 300_000);
        sendOk(alice, from, to, 150_000);
        sendRefused(alice, from, to, CAP - 450_000 + 1, RiskRule.NEW_PAYEE_CAP);
        sendOk(alice, from, to, CAP - 450_000);
        assertThat(balance(to)).isEqualTo(CAP);
    }

    @Test
    void theCapLiftsExactly24HoursAfterTheFirstTransfer() throws Exception {
        TestUser alice = user();
        long from = wallet(alice, 2_000_000);
        long to = wallet(user(), 0);

        sendOk(alice, from, to, 1); // the window opens now

        clock.advance(PERIOD.minus(1, ChronoUnit.MICROS)); // 23:59:59.999999 later
        sendRefused(alice, from, to, CAP, RiskRule.NEW_PAYEE_CAP); // 1 + CAP is over
        sendOk(alice, from, to, CAP - 1);                          // exactly at the cap

        clock.advance(Duration.of(1, ChronoUnit.MICROS));          // 24 h after the first transfer
        sendOk(alice, from, to, CAP + 1);                          // an established payee: no cap
        sendOk(alice, from, to, CAP);
    }

    @Test
    void aRefusedFirstAttemptDoesNotStartTheWindow() throws Exception {
        TestUser alice = user();
        long from = wallet(alice, 2_000_000);
        long to = wallet(user(), 0);

        sendRefused(alice, from, to, CAP + 1, RiskRule.NEW_PAYEE_CAP);
        clock.advance(PERIOD.plusHours(1));
        // Still a new payee: nothing has ever gone through to them.
        sendRefused(alice, from, to, CAP + 1, RiskRule.NEW_PAYEE_CAP);
    }

    @Test
    void eachPayerPayeePairHasItsOwnWindow() throws Exception {
        TestUser alice = user();
        TestUser bob = user();
        long aliceWallet = wallet(alice, 2_000_000);
        long bobWallet = wallet(bob, 2_000_000);
        long carol = wallet(user(), 0);
        long dave = wallet(user(), 0);

        sendOk(alice, aliceWallet, carol, CAP);
        sendOk(alice, aliceWallet, dave, CAP);    // another payee: a cap of its own
        sendOk(bob, bobWallet, carol, CAP);       // Carol is established for Alice's wallet, new for Bob's
        sendRefused(bob, bobWallet, carol, 1, RiskRule.NEW_PAYEE_CAP);
    }

    @Test
    void failedHoldsAndReversalsStillCountTowardsTheCap() throws Exception {
        TestUser alice = user();
        long from = wallet(alice, 2_000_000);
        long to = wallet(user(), 0);

        transfers.fail(holdOk(alice, from, to, 200_000), "cancelled");
        transfers.reverse(sendOk(alice, from, to, 200_000), "refund");
        assertThat(balance(from)).isEqualTo(2_000_000); // all of it came back...

        sendRefused(alice, from, to, CAP - 400_000 + 1, RiskRule.NEW_PAYEE_CAP); // ...but ₹4,000 was sent
        sendOk(alice, from, to, CAP - 400_000);
    }
}
