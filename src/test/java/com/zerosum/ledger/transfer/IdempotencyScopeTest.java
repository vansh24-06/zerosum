package com.zerosum.ledger.transfer;

import com.jayway.jsonpath.JsonPath;
import com.zerosum.ledger.ApiAuth;
import com.zerosum.ledger.TestcontainersConfiguration;
import com.zerosum.ledger.account.AccountService;
import com.zerosum.ledger.common.AccountType;
import com.zerosum.ledger.journal.JournalService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.zerosum.ledger.journal.PostingLine.credit;
import static com.zerosum.ledger.journal.PostingLine.debit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Idempotency keys belong to the user who sends them. The same key from two users is two independent
 * transfers; a user's own retry still returns the original; nobody learns whether someone else used a key.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class IdempotencyScopeTest {

    @Autowired MockMvc mvc;
    @Autowired AccountService accounts;
    @Autowired JournalService journal;
    @Autowired JdbcClient jdbc;

    ApiAuth.TestUser aliceUser, bobUser;
    long alice, bob;
    String key;

    @BeforeEach
    void setUp() throws Exception {
        key = "order-" + UUID.randomUUID();
        aliceUser = ApiAuth.newUser(mvc);
        bobUser = ApiAuth.newUser(mvc);
        long cash = accounts.open("cash:" + key, "Cash", AccountType.ASSET).id();
        alice = accounts.open("alice:" + key, "Alice", AccountType.LIABILITY, aliceUser.id()).id();
        bob = accounts.open("bob:" + key, "Bob", AccountType.LIABILITY, bobUser.id()).id();
        journal.post("top-up", List.of(debit(cash, 2_000), credit(alice, 1_000), credit(bob, 1_000)));
    }

    @Test
    void sameKeyFromTwoUsersCreatesTwoIndependentTransfers() throws Exception {
        MvcResult fromAlice = send(aliceUser, alice, bob, 300);
        MvcResult fromBob = send(bobUser, bob, alice, 200);

        assertThat(fromAlice.getResponse().getStatus()).isEqualTo(201);
        assertThat(fromBob.getResponse().getStatus()).isEqualTo(201);
        assertThat(fromBob.getResponse().getHeader("Idempotency-Replayed")).isEqualTo("false");
        assertThat(id(fromBob)).isNotEqualTo(id(fromAlice));
        // Both moved money: alice 1,000 - 300 + 200, bob 1,000 + 300 - 200.
        assertThat(accounts.balanceOf(alice).balancePaise()).isEqualTo(900);
        assertThat(accounts.balanceOf(bob).balancePaise()).isEqualTo(1_100);
        assertThat(jdbc.sql("SELECT user_id FROM idempotency_keys WHERE key = ? ORDER BY user_id")
                .param(key).query(Long.class).list())
                .containsExactlyInAnyOrder(aliceUser.id(), bobUser.id());
    }

    @Test
    void sameUserRetryingGetsTheOriginalResponse() throws Exception {
        MvcResult first = send(aliceUser, alice, bob, 300);
        send(bobUser, bob, alice, 200); // someone else's use of the key changes nothing for alice
        MvcResult retry = send(aliceUser, alice, bob, 300);

        assertThat(retry.getResponse().getStatus()).isEqualTo(200);
        assertThat(retry.getResponse().getHeader("Idempotency-Replayed")).isEqualTo("true");
        assertThat(retry.getResponse().getContentAsString()).isEqualTo(first.getResponse().getContentAsString());
        assertThat(accounts.balanceOf(alice).balancePaise()).isEqualTo(900); // 300 left once, not twice
    }

    /**
     * Before, bob sending alice's key with a different body got 422 "already used for a different
     * transfer", which told him the key exists. Now it is simply a new key for him. A different body from
     * alice herself is still her own client bug and still a 422.
     */
    @Test
    void anotherUsersKeyIsNotRevealed() throws Exception {
        send(aliceUser, alice, bob, 300);

        MvcResult fromBob = send(bobUser, bob, alice, 999);
        assertThat(fromBob.getResponse().getStatus()).isEqualTo(201);
        assertThat(fromBob.getResponse().getContentAsString()).doesNotContain("already used");
        assertThat(JsonPath.<Integer>read(fromBob.getResponse().getContentAsString(), "$.amountPaise"))
                .isEqualTo(999);

        assertThat(send(aliceUser, alice, bob, 301).getResponse().getStatus()).isEqualTo(422);
    }

    /** 10 concurrent sends of one key from each user: exactly one transfer each, the rest replays. */
    @Test
    void concurrentRetriesFromTwoUsersMakeExactlyOneTransferEach() throws Exception {
        List<Callable<MvcResult>> calls = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            calls.add(() -> send(aliceUser, alice, bob, 100));
            calls.add(() -> send(bobUser, bob, alice, 50));
        }
        List<Integer> statuses = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(20)) {
            for (Future<MvcResult> f : pool.invokeAll(calls)) {
                statuses.add(f.get().getResponse().getStatus());
            }
        }
        assertThat(statuses.stream().filter(s -> s == 201)).hasSize(2);
        assertThat(statuses.stream().filter(s -> s == 200)).hasSize(18);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM transfers WHERE idempotency_key = ?").param(key)
                .query(Long.class).single()).isEqualTo(2);
        assertThat(accounts.balanceOf(alice).balancePaise()).isEqualTo(1_000 - 100 + 50);
        assertThat(accounts.balanceOf(bob).balancePaise()).isEqualTo(1_000 + 100 - 50);
    }

    private MvcResult send(ApiAuth.TestUser user, long from, long to, long paise) throws Exception {
        return mvc.perform(post("/transfers").with(user.bearer()).header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fromAccountId": %d, "toAccountId": %d, "amountPaise": %d, "description": "order"}
                                """.formatted(from, to, paise)))
                .andReturn();
    }

    private static long id(MvcResult result) throws Exception {
        return JsonPath.<Number>read(result.getResponse().getContentAsString(), "$.id").longValue();
    }
}
