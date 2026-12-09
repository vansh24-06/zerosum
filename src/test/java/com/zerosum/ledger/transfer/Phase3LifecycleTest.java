package com.zerosum.ledger.transfer;

import com.jayway.jsonpath.JsonPath;
import com.zerosum.ledger.ApiAuth;
import com.zerosum.ledger.TestcontainersConfiguration;
import com.zerosum.ledger.account.Account;
import com.zerosum.ledger.account.AccountRepository;
import com.zerosum.ledger.account.AccountService;
import com.zerosum.ledger.common.AccountType;
import com.zerosum.ledger.common.IdempotencyConflictException;
import com.zerosum.ledger.common.IllegalTransitionException;
import com.zerosum.ledger.common.InsufficientFundsException;
import com.zerosum.ledger.common.InvalidPostingException;
import com.zerosum.ledger.journal.JournalService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.zerosum.ledger.journal.PostingLine.credit;
import static com.zerosum.ledger.journal.PostingLine.debit;
import static com.zerosum.ledger.transfer.TransferStatus.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Phase 3 proof: legal transitions only, money follows state, and the audit trail cannot be edited. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
@Timeout(120)
class Phase3LifecycleTest {

    @Autowired TransferService transfers;
    @Autowired AccountService accounts;
    @Autowired AccountRepository accountRows;
    @Autowired JournalService journal;
    @Autowired JdbcClient jdbc;
    @Autowired MockMvc mvc;

    Account alice, bob, inFlight;
    RequestPostProcessor admin;
    long inFlightBefore;

    @BeforeEach
    void fundAlice() {
        String run = UUID.randomUUID().toString();
        Account cash = accounts.open("cash:" + run, "Cash", AccountType.ASSET);
        alice = accounts.open("alice:" + run, "Alice", AccountType.LIABILITY);
        bob = accounts.open("bob:" + run, "Bob", AccountType.LIABILITY);
        journal.post("top-up", List.of(debit(cash.id(), 1_000), credit(alice.id(), 1_000)));
        inFlight = accountRows.findByCode(TransferService.IN_FLIGHT_CODE).orElseThrow();
        inFlightBefore = balance(inFlight);
    }

    @Test
    void holdThenComplete() {
        Transfer t = start(true);
        assertThat(t.status()).isEqualTo(PENDING);
        assertBalances(600, 0, 400);

        assertThat(transfers.complete(t.id()).status()).isEqualTo(COMPLETED);
        assertBalances(600, 400, 0);
        assertThat(transfers.events(t.id())).extracting(TransferEvent::toStatus).containsExactly(PENDING, COMPLETED);
    }

    @Test
    void holdThenFailRefundsThePayer() {
        Transfer t = start(true);
        transfers.fail(t.id(), "payee bank down");
        assertBalances(1_000, 0, 0);
        assertThat(transfers.events(t.id()).getLast().reason()).isEqualTo("payee bank down");
    }

    @Test
    void heldMoneyCannotBeSpentTwice() {
        start(true);
        assertThatThrownBy(() -> transfers.transfer(UUID.randomUUID().toString(),
                new TransferCommand(alice.id(), bob.id(), 601, "too much")))
                .isInstanceOf(InsufficientFundsException.class);
    }

    @Test
    void reversalPostsANewTransactionAndKeepsHistory() {
        Transfer t = start(false);
        assertThat(transfers.reverse(t.id(), "refund").status()).isEqualTo(REVERSED);
        assertBalances(1_000, 0, 0);
        assertThat(journal.entriesForAccount(bob.id())).hasSize(2); // credit, then the reversing debit
    }

    @Test
    void cannotReverseMoneyThePayeeAlreadySpent() {
        Transfer t = start(false);
        transfers.transfer(UUID.randomUUID().toString(), new TransferCommand(bob.id(), alice.id(), 1, "spend"));
        assertThatThrownBy(() -> transfers.reverse(t.id(), "refund")).isInstanceOf(InsufficientFundsException.class);
        assertThat(transfers.get(t.id()).status()).isEqualTo(COMPLETED);
        assertThat(transfers.events(t.id())).hasSize(1);
    }

    @Test
    void repeatedTransitionsMoveMoneyOnce() {
        Transfer t = start(true);
        transfers.complete(t.id());
        transfers.complete(t.id());
        assertBalances(600, 400, 0);
        transfers.reverse(t.id(), "refund");
        transfers.reverse(t.id(), "refund");
        assertBalances(1_000, 0, 0);
        assertThat(transfers.events(t.id())).hasSize(3);
    }

    @Test
    void illegalTransitionsAreRejected() {
        Transfer pending = start(true);
        assertThatThrownBy(() -> transfers.reverse(pending.id(), "x")).isInstanceOf(IllegalTransitionException.class);
        transfers.fail(pending.id(), "x");
        assertThatThrownBy(() -> transfers.complete(pending.id())).isInstanceOf(IllegalTransitionException.class);

        Transfer done = start(false);
        assertThatThrownBy(() -> transfers.fail(done.id(), "x")).isInstanceOf(IllegalTransitionException.class);
        transfers.reverse(done.id(), "x");
        assertThatThrownBy(() -> transfers.complete(done.id())).isInstanceOf(IllegalTransitionException.class);
    }

    @Test
    void holdIsPartOfTheIdempotentRequest() {
        String key = UUID.randomUUID().toString();
        TransferCommand hold = new TransferCommand(alice.id(), bob.id(), 400, "pay", true);
        Transfer t = transfers.transfer(key, hold).transfer();
        transfers.complete(t.id());
        TransferService.Result retry = transfers.transfer(key, hold);
        assertThat(retry.replayed()).isTrue();
        assertThat(retry.transfer().status()).isEqualTo(COMPLETED);
        assertThatThrownBy(() -> transfers.transfer(key, new TransferCommand(alice.id(), bob.id(), 400, "pay")))
                .isInstanceOf(IdempotencyConflictException.class);
    }

    @Test
    void customersCannotUseTheInFlightAccount() {
        assertThatThrownBy(() -> transfers.transfer(UUID.randomUUID().toString(),
                new TransferCommand(alice.id(), inFlight.id(), 1, "x"))).isInstanceOf(InvalidPostingException.class);
    }

    @Test
    void racingCompleteAndFailHaveOneWinner() throws Exception {
        for (int round = 0; round < 10; round++) {
            Transfer t = transfers.transfer(UUID.randomUUID().toString(),
                    new TransferCommand(alice.id(), bob.id(), 10, "race", true)).transfer();
            CountDownLatch go = new CountDownLatch(1);
            int rejected = 0;
            try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
                List<Future<Boolean>> futures = new ArrayList<>();
                for (int i = 0; i < 8; i++) {
                    boolean complete = i % 2 == 0;
                    futures.add(pool.submit(() -> {
                        go.await();
                        try {
                            if (complete) {
                                transfers.complete(t.id());
                            } else {
                                transfers.fail(t.id(), "race");
                            }
                            return true;
                        } catch (IllegalTransitionException e) {
                            return false; // any other exception fails the test
                        }
                    }));
                }
                go.countDown();
                for (Future<Boolean> f : futures) {
                    if (!f.get()) {
                        rejected++;
                    }
                }
            }
            assertThat(rejected).isEqualTo(4);
            assertThat(transfers.events(t.id())).hasSize(2);
        }
        assertThat(balance(inFlight)).isEqualTo(inFlightBefore);
        assertThat(balance(alice) + balance(bob)).isEqualTo(1_000);
    }

    @Test
    void databaseRejectsBadEventsAndEdits() {
        Transfer t = start(false);
        long txn = journal.post("spare", List.of(debit(alice.id(), 1), credit(bob.id(), 1))).id();
        String insert = "INSERT INTO transfer_events (transfer_id, from_status, to_status, reason, ledger_transaction_id) "
                + "VALUES (?, ?, ?, 'rogue', ?)";
        // Legal edge, but not from the current status.
        assertThatThrownBy(() -> jdbc.sql(insert).params(t.id(), "PENDING", "FAILED", txn).update())
                .hasMessageContaining("is COMPLETED");
        // Right starting status, but not a legal edge.
        assertThatThrownBy(() -> jdbc.sql(insert).params(t.id(), "COMPLETED", "FAILED", txn).update())
                .hasMessageContaining("legal_transition");
        for (String sql : List.of("UPDATE transfer_events SET reason = 'x'", "DELETE FROM transfer_events",
                "UPDATE transfers SET amount_paise = 1", "TRUNCATE transfer_events CASCADE", "TRUNCATE transfers CASCADE")) {
            assertThatThrownBy(() -> jdbc.sql(sql).update()).hasMessageContaining("append-only");
        }
    }

    @Test
    void databaseRejectsATransferWithoutAnEvent() {
        String key = UUID.randomUUID().toString();
        long txn = journal.post("spare", List.of(debit(alice.id(), 1), credit(bob.id(), 1))).id();
        jdbc.sql("INSERT INTO idempotency_keys (key) VALUES (?)").param(key).update();
        assertThatThrownBy(() -> jdbc.sql("""
                        INSERT INTO transfers (idempotency_key, from_account_id, to_account_id, amount_paise,
                                               description, ledger_transaction_id) VALUES (?, ?, ?, 1, 'rogue', ?)
                        """).params(key, alice.id(), bob.id(), txn).update())
                .hasMessageContaining("has no event");
    }

    /** The payer's owner starts the transfer; an admin settles it. */
    @Test
    void httpLifecycle() throws Exception {
        ApiAuth.TestUser payer = ApiAuth.newUser(mvc);
        long wallet = accounts.open("payer:" + payer.username(), "Payer", AccountType.LIABILITY, payer.id()).id();
        journal.post("move", List.of(debit(alice.id(), 400), credit(wallet, 400)));
        admin = ApiAuth.admin(mvc);

        String json = mvc.perform(post("/transfers").with(payer.bearer())
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"fromAccountId": %d, "toAccountId": %d, "amountPaise": 400,
                                 "description": "pay", "hold": true}""".formatted(wallet, bob.id())))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("PENDING"))
                .andReturn().getResponse().getContentAsString();
        long id = ((Number) JsonPath.read(json, "$.id")).longValue();
        String reason = "{\"reason\": \"refund\"}";

        reverse(id, reason).andExpect(status().isConflict());
        mvc.perform(post("/transfers/{id}/complete", id).with(admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"));
        mvc.perform(post("/transfers/{id}/fail", id).with(admin).contentType(MediaType.APPLICATION_JSON).content(reason))
                .andExpect(status().isConflict());
        reverse(id, "{\"reason\": \" \"}").andExpect(status().isBadRequest());
        reverse(id, reason).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("REVERSED"));
        mvc.perform(get("/transfers/{id}/events", id).with(payer.bearer())).andExpect(jsonPath("$.length()").value(3))
                .andExpect(jsonPath("$[2].reason").value("refund"));
        reverse(987_654_321L, reason).andExpect(status().isNotFound());
        mvc.perform(get("/transfers/{id}/events", 987_654_321L).with(admin)).andExpect(status().isNotFound());
    }

    private ResultActions reverse(long id, String body) throws Exception {
        return mvc.perform(post("/transfers/{id}/reverse", id).with(admin)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private Transfer start(boolean hold) {
        return transfers.transfer(UUID.randomUUID().toString(),
                new TransferCommand(alice.id(), bob.id(), 400, "pay", hold)).transfer();
    }

    private void assertBalances(long a, long b, long held) {
        assertThat(balance(alice)).isEqualTo(a);
        assertThat(balance(bob)).isEqualTo(b);
        assertThat(balance(inFlight) - inFlightBefore).isEqualTo(held);
    }

    private long balance(Account a) {
        return accounts.balanceOf(a.id()).balancePaise();
    }
}
