package com.zerosum.ledger.risk;

import com.zerosum.ledger.ApiAuth;
import com.zerosum.ledger.ApiAuth.TestUser;
import com.zerosum.ledger.LedgerApplication;
import com.zerosum.ledger.TestcontainersConfiguration;
import com.zerosum.ledger.transfer.TransferCommand;
import com.zerosum.ledger.transfer.TransferService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Phase 7 item 4: kill switches. Freezing a wallet stops money leaving it (money may still arrive); pausing
 * stops every transfer. Each change is an audited event (admin id, reason) stored in Postgres, so it holds
 * across a restart, proved here by booting a second copy of the app against the same database.
 */
@SpringBootTest(properties = {"ledger.outbox.enabled=false", "ledger.transfers.hold-expiry.enabled=false"})
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class KillSwitchTest extends RiskTestSupport {

    @Autowired TransferService transfers;
    @Autowired KillSwitchService switches;
    @Autowired PostgreSQLContainer postgres;

    RequestPostProcessor admin;
    long adminId;

    @BeforeEach
    void setUpAdmin() throws Exception {
        admin = ApiAuth.admin(mvc);
        adminId = jdbc.sql("SELECT id FROM users WHERE username = ?").param(ApiAuth.ADMIN).query(Long.class).single();
    }

    /** A paused switch would break every later test in this context. */
    @AfterEach
    void resume() {
        switches.setPaused(adminId, false, "test cleanup");
    }

    @Test
    void aFrozenWalletCanReceiveButNotSend() throws Exception {
        TestUser alice = user();
        TestUser bob = user();
        long aliceWallet = wallet(alice, 10_000);
        long bobWallet = wallet(bob, 10_000);

        switchWallet(aliceWallet, "freeze", "suspected account takeover")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.on").value(true))
                .andExpect(jsonPath("$.changed").value(true))
                .andExpect(jsonPath("$.lastChange.adminUserId").value(adminId))
                .andExpect(jsonPath("$.lastChange.reason").value("suspected account takeover"));

        long entries = ledgerEntries(aliceWallet);
        String body = sendRefused(alice, aliceWallet, bobWallet, 100, RiskRule.WALLET_FROZEN);
        assertThat(detail(body)).isEqualTo("This wallet is frozen: no money can leave it. Please contact support");
        assertThat(ledgerEntries(aliceWallet)).isEqualTo(entries);
        assertThat(decisionsFrom(aliceWallet)).extracting(RiskDecision::rule).containsExactly(RiskRule.WALLET_FROZEN);

        sendOk(bob, bobWallet, aliceWallet, 100); // incoming is still allowed
        assertThat(balance(aliceWallet)).isEqualTo(10_100);

        switchWallet(aliceWallet, "unfreeze", "customer verified by phone").andExpect(status().isOk())
                .andExpect(jsonPath("$.on").value(false)).andExpect(jsonPath("$.changed").value(true));
        sendOk(alice, aliceWallet, bobWallet, 100);

        // The audit trail: both changes, by whom and why, in order.
        assertThat(jdbc.sql("""
                        SELECT frozen || ' ' || admin_user_id || ' ' || reason FROM wallet_freeze_events
                         WHERE account_id = ? ORDER BY id""").param(aliceWallet).query(String.class).list())
                .containsExactly("true " + adminId + " suspected account takeover",
                        "false " + adminId + " customer verified by phone");
    }

    @Test
    void frozenIsCheckedBeforeFunds() throws Exception {
        TestUser alice = user();
        long empty = wallet(alice, 0);
        long to = wallet(user(), 0);
        switchWallet(empty, "freeze", "fraud").andExpect(status().isOk());

        sendRefused(alice, empty, to, 100, RiskRule.WALLET_FROZEN); // not "insufficient funds"
    }

    @Test
    void repeatingASwitchChangesAndRecordsNothing() throws Exception {
        long w = wallet(user(), 0);

        switchWallet(w, "unfreeze", "was never frozen").andExpect(jsonPath("$.changed").value(false))
                .andExpect(jsonPath("$.on").value(false));
        switchWallet(w, "freeze", "first").andExpect(jsonPath("$.changed").value(true));
        switchWallet(w, "freeze", "second").andExpect(jsonPath("$.changed").value(false))
                .andExpect(jsonPath("$.lastChange.reason").value("first"));

        assertThat(jdbc.sql("SELECT COUNT(*) FROM wallet_freeze_events WHERE account_id = ?").param(w)
                .query(Long.class).single()).isOne();
    }

    @Test
    void switchRequestsAreValidated() throws Exception {
        long w = wallet(user(), 0);

        switchWallet(w, "freeze", " ").andExpect(status().isBadRequest());               // a reason is required
        switchWallet(999_999_999L, "freeze", "no such wallet").andExpect(status().isNotFound());
        switchWallet(cash, "freeze", "not a wallet").andExpect(status().isUnprocessableContent());
        mvc.perform(post("/admin/transfers/pause").with(admin).contentType(MediaType.APPLICATION_JSON)
                .content("{}")).andExpect(status().isBadRequest());
    }

    @Test
    void anAdminCanStillSettleAFrozenWalletsHold() throws Exception {
        TestUser alice = user();
        long from = wallet(alice, 10_000);
        long to = wallet(user(), 0);
        long hold = holdOk(alice, from, to, 5_000);

        switchWallet(from, "freeze", "fraud").andExpect(status().isOk());
        // The money already left the wallet when the hold was made; settling it is the bank's call.
        mvc.perform(post("/transfers/{id}/complete", hold).with(admin)).andExpect(status().isOk());
        assertThat(balance(to)).isEqualTo(5_000);
    }

    @Test
    void theGlobalSwitchPausesEveryTransferButReplaysStillAnswer() throws Exception {
        TestUser alice = user();
        TestUser bob = user();
        long aliceWallet = wallet(alice, 10_000);
        long bobWallet = wallet(bob, 10_000);
        String earlier = UUID.randomUUID().toString();
        send(alice, aliceWallet, bobWallet, 100, earlier).andExpect(status().isCreated());

        pause("pause", "bank-wide incident").andExpect(jsonPath("$.on").value(true))
                .andExpect(jsonPath("$.changed").value(true));

        String body = sendRefused(alice, aliceWallet, bobWallet, 100, RiskRule.TRANSFERS_PAUSED);
        assertThat(detail(body)).isEqualTo("Transfers are paused for now. Please try again later");
        sendRefused(bob, bobWallet, aliceWallet, 100, RiskRule.TRANSFERS_PAUSED);
        // A retry of a transfer that already happened moves no money: it still gets its answer.
        send(alice, aliceWallet, bobWallet, 100, earlier).andExpect(status().isOk());

        mvc.perform(get("/admin/risk/status").with(admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.transfers.on").value(true))
                .andExpect(jsonPath("$.transfers.lastChange.reason").value("bank-wide incident"));

        pause("resume", "incident over").andExpect(jsonPath("$.on").value(false));
        sendOk(alice, aliceWallet, bobWallet, 100);
        assertThat(balance(bobWallet)).isEqualTo(10_200);
    }

    @Test
    void statusListsFrozenWallets() throws Exception {
        long a = wallet(user(), 0);
        long b = wallet(user(), 0);
        switchWallet(a, "freeze", "case 1").andExpect(status().isOk());
        switchWallet(b, "freeze", "case 2").andExpect(status().isOk());
        switchWallet(a, "unfreeze", "cleared").andExpect(status().isOk());

        String json = mvc.perform(get("/admin/risk/status").with(admin)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        List<Integer> frozen = com.jayway.jsonpath.JsonPath.read(json, "$.frozenWallets[*].accountId");
        assertThat(frozen).contains((int) b).doesNotContain((int) a);
    }

    /**
     * Restart: a second, fresh copy of the application (new beans, nothing in memory) on the same database
     * still refuses. The state is only ever read from Postgres, never cached.
     */
    @Test
    void switchesSurviveARestart() throws Exception {
        TestUser alice = user();
        long frozen = wallet(alice, 10_000);
        long other = wallet(alice, 10_000);
        long to = wallet(user(), 0);
        switchWallet(frozen, "freeze", "survives restart").andExpect(status().isOk());

        try (ConfigurableApplicationContext restarted = restartedApp()) {
            TransferService fresh = restarted.getBean(TransferService.class);
            assertThat(fresh).isNotSameAs(transfers);
            assertThatThrownBy(() -> fresh.transfer(UUID.randomUUID().toString(),
                    new TransferCommand(frozen, to, 100, "after restart")))
                    .isInstanceOf(RiskRefusedException.class).hasMessageContaining("frozen");

            pause("pause", "survives restart too").andExpect(status().isOk()); // flipped by the first copy...
            assertThatThrownBy(() -> fresh.transfer(UUID.randomUUID().toString(),
                    new TransferCommand(other, to, 100, "after restart")))
                    .isInstanceOf(RiskRefusedException.class).hasMessageContaining("paused"); // ...seen by the second
        }
    }

    // ---- helpers ----

    private ResultActions switchWallet(long accountId, String action, String reason) throws Exception {
        return mvc.perform(post("/admin/wallets/{id}/" + action, accountId).with(admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"reason\": \"" + reason + "\"}"));
    }

    private ResultActions pause(String action, String reason) throws Exception {
        return mvc.perform(post("/admin/transfers/" + action).with(admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"reason\": \"" + reason + "\"}"));
    }

    /**
     * The real application, started from scratch against this test's Postgres, on a random port, jobs off.
     * Settings go in as command-line arguments: those override application.yaml. (The builder's
     * {@code properties(...)} would only set defaults, which application.yaml's localhost datasource beats.)
     */
    private ConfigurableApplicationContext restartedApp() {
        return new SpringApplicationBuilder(LedgerApplication.class).run(
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--server.port=0",
                "--ledger.outbox.enabled=false",
                "--ledger.transfers.hold-expiry.enabled=false",
                "--ledger.reconciliation.enabled=false");
    }
}
