package com.zerosum.ledger.risk;

import com.zerosum.ledger.ApiAuth;
import com.zerosum.ledger.ApiAuth.TestUser;
import com.zerosum.ledger.TestcontainersConfiguration;
import com.zerosum.ledger.transfer.TransferCommand;
import com.zerosum.ledger.transfer.TransferService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Phase 7 item 1: what a refusal does, shown with the per-transfer maximum (₹100.00 here). A refused
 * transfer writes nothing to the ledger, answers 422 with a reason code, leaves its idempotency key free,
 * and is recorded in risk_decisions: who, what, which rule, why.
 */
@SpringBootTest(properties = {"ledger.outbox.enabled=false", "ledger.transfers.hold-expiry.enabled=false",
        "ledger.risk.max-transfer-paise=10000"})
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class RiskRefusalTest extends RiskTestSupport {

    static final long MAX = 10_000;

    @Autowired TransferService transfers;
    @Autowired KillSwitchService switches;

    @Test
    void transferAtTheMaximumIsAllowed() throws Exception {
        TestUser alice = user();
        long from = wallet(alice, 50_000);
        long to = wallet(user(), 0);

        sendOk(alice, from, to, MAX);

        assertThat(balance(to)).isEqualTo(MAX);
        assertThat(decisionsFrom(from)).isEmpty();
    }

    @Test
    void onePaisaOverIsRefusedWritesNoLedgerEntriesAndIsRecorded() throws Exception {
        TestUser alice = user();
        long from = wallet(alice, 50_000);
        long to = wallet(user(), 0);
        long entriesBefore = ledgerEntries(from) + ledgerEntries(to);
        String key = "too-big-" + UUID.randomUUID();

        String body = send(alice, from, to, MAX + 1, key)
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("MAX_AMOUNT"))
                .andExpect(jsonPath("$.title").value("Refused by risk check"))
                .andReturn().getResponse().getContentAsString();

        assertThat(detail(body)).isEqualTo("₹100.01 is over the ₹100.00 limit for one transfer");
        // Nothing moved, nothing was written: no entries, no transfer row, balances as before.
        assertThat(ledgerEntries(from) + ledgerEntries(to)).isEqualTo(entriesBefore);
        assertThat(transfersFrom(from)).isZero();
        assertThat(balance(from)).isEqualTo(50_000);
        // ...but the refusal itself is on record.
        assertThat(decisionsFrom(from)).singleElement().satisfies(d -> {
            assertThat(d.userId()).isEqualTo(alice.id());
            assertThat(d.toAccountId()).isEqualTo(to);
            assertThat(d.amountPaise()).isEqualTo(MAX + 1);
            assertThat(d.idempotencyKey()).isEqualTo(key);
            assertThat(d.rule()).isEqualTo(RiskRule.MAX_AMOUNT);
            assertThat(d.reason()).isEqualTo(detail(body));
        });

        // The refusal rolled back the key claim, like insufficient funds does: the key works for a new attempt.
        send(alice, from, to, MAX, key).andExpect(status().isCreated());
        assertThat(balance(to)).isEqualTo(MAX);
    }

    @Test
    void everyAttemptIsRecordedAndInternalCallersToo() throws Exception {
        TestUser alice = user();
        long from = wallet(alice, 50_000);
        long to = wallet(user(), 0);

        sendRefused(alice, from, to, MAX + 1, RiskRule.MAX_AMOUNT);
        sendRefused(alice, from, to, MAX + 1, RiskRule.MAX_AMOUNT);
        // Called directly (back office, jobs): the same rules, recorded with no user.
        assertThatThrownBy(() -> transfers.transfer(UUID.randomUUID().toString(),
                new TransferCommand(from, to, 20_000, "internal")))
                .isInstanceOf(RiskRefusedException.class)
                .extracting(e -> ((RiskRefusedException) e).rule()).isEqualTo(RiskRule.MAX_AMOUNT);

        assertThat(decisionsFrom(from)).extracting(RiskDecision::userId)
                .containsExactly(alice.id(), alice.id(), null);
        assertThat(ledgerEntries(to)).isZero();
    }

    @Test
    void aReplayOfASuccessfulTransferIsNotRiskCheckedAgain() throws Exception {
        TestUser alice = user();
        long from = wallet(alice, 50_000);
        long to = wallet(user(), 0);
        String key = UUID.randomUUID().toString();

        send(alice, from, to, MAX, key).andExpect(status().isCreated());
        send(alice, from, to, MAX, key).andExpect(status().isOk());

        assertThat(balance(to)).isEqualTo(MAX);
        assertThat(decisionsFrom(from)).isEmpty();
    }

    /** When several rules apply, the first in {@link RiskRule} order is the one reported. */
    @Test
    void rulesAreCheckedInOrder() throws Exception {
        TestUser alice = user();
        long from = wallet(alice, 50_000);
        long to = wallet(user(), 0);
        long admin = jdbc.sql("SELECT id FROM users WHERE username = ?").param(ApiAuth.ADMIN).query(Long.class).single();
        try {
            switches.setFrozen(admin, from, true, "order test");
            switches.setPaused(admin, true, "order test");
            sendRefused(alice, from, to, MAX + 1, RiskRule.TRANSFERS_PAUSED);

            switches.setPaused(admin, false, "order test");
            sendRefused(alice, from, to, MAX + 1, RiskRule.WALLET_FROZEN);

            switches.setFrozen(admin, from, false, "order test");
            sendRefused(alice, from, to, MAX + 1, RiskRule.MAX_AMOUNT);
        } finally {
            switches.setPaused(admin, false, "order test cleanup");
        }
    }

    @Test
    void decisionsAreListedNewestFirstForAdminsOnly() throws Exception {
        TestUser alice = user();
        long from = wallet(alice, 50_000);
        long to = wallet(user(), 0);
        sendRefused(alice, from, to, MAX + 1, RiskRule.MAX_AMOUNT);
        sendRefused(alice, from, to, MAX + 2, RiskRule.MAX_AMOUNT);

        mvc.perform(get("/admin/risk-decisions").param("limit", "2").with(ApiAuth.admin(mvc)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].amountPaise").value(MAX + 2))
                .andExpect(jsonPath("$.items[0].rule").value("MAX_AMOUNT"))
                .andExpect(jsonPath("$.items[0].userId").value(alice.id()))
                .andExpect(jsonPath("$.items[1].amountPaise").value(MAX + 1));
        mvc.perform(get("/admin/risk-decisions").with(alice.bearer())).andExpect(status().isForbidden());
        mvc.perform(get("/admin/risk-decisions")).andExpect(status().isUnauthorized());
    }
}
