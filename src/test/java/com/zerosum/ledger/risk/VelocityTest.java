package com.zerosum.ledger.risk;

import com.zerosum.ledger.ApiAuth.TestUser;
import com.zerosum.ledger.MutableClock;
import com.zerosum.ledger.TestcontainersConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;

import java.time.Duration;
import java.time.temporal.ChronoUnit;

import static com.zerosum.ledger.risk.LimitRules.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Phase 7 item 2: the velocity limit (3 transfers per wallet per 60 s here), a sliding window measured by
 * the injected clock. The clock stands still unless a test moves it, so "at the same instant" is exact.
 */
@SpringBootTest(properties = {OUTBOX_OFF, EXPIRY_OFF, DAILY_PROP, VELOCITY_PROP, WINDOW_PROP})
@AutoConfigureMockMvc
@Import({TestcontainersConfiguration.class, MutableClock.Config.class})
class VelocityTest extends RiskTestSupport {

    @Autowired MutableClock clock;

    @Test
    void upToTheLimitIsAllowedAndOneMoreIsRefused() throws Exception {
        TestUser alice = user();
        long from = wallet(alice, 100_000);
        long to = wallet(user(), 0);

        sendOk(alice, from, to, 1);
        sendOk(alice, from, to, 1);
        holdOk(alice, from, to, 1); // a hold is a transfer too: the 3rd, at the limit
        String body = sendRefused(alice, from, to, 1, RiskRule.VELOCITY);

        assertThat(detail(body)).isEqualTo("This wallet already made 3 transfers in the last 1 min");
        assertThat(transfersFrom(from)).isEqualTo(VELOCITY);
    }

    @Test
    void theWindowSlides() throws Exception {
        TestUser alice = user();
        long from = wallet(alice, 100_000);
        long to = wallet(user(), 0);
        // At t = 0 s, 10 s and 20 s.
        for (int i = 0; i < VELOCITY; i++) {
            sendOk(alice, from, to, 1);
            clock.advance(Duration.ofSeconds(10));
        }
        // Now t = 30 s. Move to t = 59.999999 s: the first transfer is still inside the window.
        clock.advance(Duration.ofSeconds(WINDOW_SECONDS - 30).minus(1, ChronoUnit.MICROS));
        sendRefused(alice, from, to, 1, RiskRule.VELOCITY);

        clock.advance(Duration.of(1, ChronoUnit.MICROS));   // t = 60 s: the first one is out, a slot is free
        sendOk(alice, from, to, 1);
        sendRefused(alice, from, to, 1, RiskRule.VELOCITY); // and only one: the 10 s one is still inside

        clock.advance(Duration.ofSeconds(10));               // t = 70 s: the 10 s one is out
        sendOk(alice, from, to, 1);
    }

    @Test
    void refusedAttemptsDoNotUseUpTheRate() throws Exception {
        TestUser alice = user();
        long from = wallet(alice, 100);
        long to = wallet(user(), 0);

        // Three refusals for insufficient funds: no transfer was created, so none counts.
        for (int i = 0; i < 3; i++) {
            send(alice, from, to, 1_000).andExpect(status().isUnprocessableContent());
        }
        for (int i = 0; i < VELOCITY; i++) {
            sendOk(alice, from, to, 1);
        }
        sendRefused(alice, from, to, 1, RiskRule.VELOCITY);
    }

    @Test
    void theLimitIsPerWalletAndIncomingTransfersDontCount() throws Exception {
        TestUser alice = user();
        TestUser bob = user();
        long aliceFirst = wallet(alice, 100_000);
        long aliceSecond = wallet(alice, 100_000);
        long bobWallet = wallet(bob, 100_000);

        for (int i = 0; i < VELOCITY; i++) {
            sendOk(alice, aliceFirst, bobWallet, 1);
        }
        sendRefused(alice, aliceFirst, bobWallet, 1, RiskRule.VELOCITY);
        sendOk(alice, aliceSecond, bobWallet, 1);  // another wallet of the same user
        sendOk(bob, bobWallet, aliceFirst, 1);     // Bob received 4, he still has his own 3
    }
}
