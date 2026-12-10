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
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static com.zerosum.ledger.journal.PostingLine.credit;
import static com.zerosum.ledger.journal.PostingLine.debit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** GET /transfers: users see what they pay or receive; admins see all; filters by account and status. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class TransferListTest {

    @Autowired MockMvc mvc;
    @Autowired AccountService accounts;
    @Autowired JournalService journal;
    @Autowired TransferService transfers;

    ApiAuth.TestUser alice, bob, carol;
    long aliceWallet, bobWallet, carolWallet;

    @BeforeEach
    void setUp() throws Exception {
        String run = UUID.randomUUID().toString().substring(0, 8);
        alice = ApiAuth.newUser(mvc);
        bob = ApiAuth.newUser(mvc);
        carol = ApiAuth.newUser(mvc);
        long cash = accounts.open("cash:" + run, "Cash", AccountType.ASSET).id();
        aliceWallet = accounts.open("alice:" + run, "Alice", AccountType.LIABILITY, alice.id()).id();
        bobWallet = accounts.open("bob:" + run, "Bob", AccountType.LIABILITY, bob.id()).id();
        carolWallet = accounts.open("carol:" + run, "Carol", AccountType.LIABILITY, carol.id()).id();
        journal.post("top-up", List.of(debit(cash, 100_000), credit(aliceWallet, 50_000),
                credit(carolWallet, 50_000)));
    }

    @Test
    void withoutATokenIs401() throws Exception {
        mvc.perform(get("/transfers")).andExpect(status().isUnauthorized());
    }

    @Test
    void filteringBySomeoneElsesAccountIs403() throws Exception {
        mvc.perform(get("/transfers").with(alice.bearer()).param("accountId", "" + carolWallet))
                .andExpect(status().isForbidden());
    }

    @Test
    void payerAndPayeeSeeTheirTransfersOthersDoNotAndAdminsSeeAll() throws Exception {
        long alicePaysBob = pay(alice, aliceWallet, bobWallet, 1_000);
        long carolPaysBob = pay(carol, carolWallet, bobWallet, 2_000);
        long carolPaysAlice = pay(carol, carolWallet, aliceWallet, 3_000);

        assertThat(ids(get("/transfers").with(alice.bearer()))).containsExactly(carolPaysAlice, alicePaysBob);
        assertThat(ids(get("/transfers").with(bob.bearer()))).containsExactly(carolPaysBob, alicePaysBob);
        assertThat(ids(get("/transfers").with(carol.bearer()))).containsExactly(carolPaysAlice, carolPaysBob);
        assertThat(ids(get("/transfers").with(alice.bearer()).param("accountId", "" + aliceWallet)))
                .containsExactly(carolPaysAlice, alicePaysBob);

        var admin = ApiAuth.admin(mvc);
        assertThat(ids(get("/transfers").with(admin).param("accountId", "" + bobWallet)))
                .containsExactly(carolPaysBob, alicePaysBob);
        assertThat(ids(get("/transfers").with(admin).param("limit", "200")))
                .contains(alicePaysBob, carolPaysBob, carolPaysAlice);

        mvc.perform(get("/transfers").with(alice.bearer()))
                .andExpect(jsonPath("$.items[1].amountPaise").value(1_000))
                .andExpect(jsonPath("$.items[1].status").value("COMPLETED"))
                .andExpect(jsonPath("$.nextCursor").doesNotExist());
    }

    @Test
    void statusFilterUsesTheLatestEvent() throws Exception {
        long reversed = pay(alice, aliceWallet, bobWallet, 1_000);
        long completed = pay(alice, aliceWallet, bobWallet, 2_000);
        transfers.reverse(reversed, "customer dispute");

        assertThat(ids(get("/transfers").with(alice.bearer()).param("status", "REVERSED")))
                .containsExactly(reversed);
        assertThat(ids(get("/transfers").with(alice.bearer()).param("status", "COMPLETED")))
                .containsExactly(completed);
        mvc.perform(get("/transfers").with(alice.bearer()).param("status", "LOST"))
                .andExpect(status().isBadRequest());
    }

    /** It is both paid from and paid to one of her wallets: the two index scans must not show it twice. */
    @Test
    void aTransferBetweenTwoOfMyOwnWalletsIsListedOnce() throws Exception {
        long savings = accounts.open("savings:" + UUID.randomUUID(), "Savings", AccountType.LIABILITY, alice.id()).id();
        long toBob = pay(alice, aliceWallet, bobWallet, 100);
        long toSelf = pay(alice, aliceWallet, savings, 200);

        assertThat(ids(get("/transfers").with(alice.bearer()))).containsExactly(toSelf, toBob);
        assertThat(ids(get("/transfers").with(alice.bearer()).param("accountId", "" + savings)))
                .containsExactly(toSelf);
    }

    /**
     * The status filter is applied inside each index scan, before the page is cut: every page is full until
     * the last, even when most of the user's transfers have another status.
     */
    @Test
    void filteredPagesAreFullAndInOrder() throws Exception {
        List<Long> reversed = new ArrayList<>();
        List<Long> completed = new ArrayList<>();
        for (int i = 1; i <= 9; i++) {
            boolean incoming = i % 2 == 0; // mix both sides: Carol pays Alice, Alice pays Bob
            long id = incoming ? pay(carol, carolWallet, aliceWallet, i * 10) : pay(alice, aliceWallet, bobWallet, i * 10);
            if (i % 3 != 0) {
                transfers.reverse(id, "test");
                reversed.add(id);
            } else {
                completed.add(id);
            }
        }

        assertThat(walk(alice, "REVERSED", 2)).isEqualTo(reversed.reversed());   // 6: pages of 2, 2, 2
        assertThat(walk(alice, "COMPLETED", 2)).isEqualTo(completed.reversed()); // 3: pages of 2, 1
        assertThat(walk(alice, null, 4)).hasSize(9);
    }

    /** Follows nextCursor to the end; asserts every page but the last is full. */
    private List<Long> walk(ApiAuth.TestUser user, String status, int limit) throws Exception {
        List<Long> seen = new ArrayList<>();
        Number cursor = null;
        do {
            var request = get("/transfers").with(user.bearer()).param("limit", "" + limit);
            if (status != null) {
                request.param("status", status);
            }
            if (cursor != null) {
                request.param("cursor", cursor.toString());
            }
            String body = mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            List<Number> ids = JsonPath.read(body, "$.items[*].id");
            cursor = JsonPath.read(body, "$.nextCursor");
            if (cursor != null) {
                assertThat(ids).as("a page before the last is full").hasSize(limit);
            }
            ids.forEach(id -> seen.add(id.longValue()));
        } while (cursor != null);
        return seen;
    }

    @Test
    void pagesWalkEveryTransferOnceNewestFirst() throws Exception {
        List<Long> made = new ArrayList<>();
        for (int i = 1; i <= 7; i++) {
            made.add(pay(alice, aliceWallet, bobWallet, i * 100));
        }

        List<Long> seen = new ArrayList<>();
        List<Integer> sizes = new ArrayList<>();
        Number cursor = null;
        do {
            var request = get("/transfers").with(bob.bearer()).param("limit", "3");
            if (cursor != null) {
                request.param("cursor", cursor.toString());
            }
            String body = mvc.perform(request).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            List<Number> ids = JsonPath.read(body, "$.items[*].id");
            sizes.add(ids.size());
            ids.forEach(id -> seen.add(id.longValue()));
            cursor = JsonPath.read(body, "$.nextCursor");
        } while (cursor != null);

        assertThat(sizes).containsExactly(3, 3, 1);
        assertThat(seen).isEqualTo(made.reversed());
        mvc.perform(get("/transfers").with(bob.bearer()).param("limit", "201")).andExpect(status().isBadRequest());
        mvc.perform(get("/transfers").with(bob.bearer()).param("cursor", "-5")).andExpect(status().isBadRequest());
    }

    private long pay(ApiAuth.TestUser payer, long from, long to, long paise) {
        return transfers.transfer(payer.id(), UUID.randomUUID().toString(),
                new TransferCommand(from, to, paise, "test", false)).transfer().id();
    }

    private List<Long> ids(org.springframework.test.web.servlet.RequestBuilder request) throws Exception {
        String body = mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        List<Number> ids = JsonPath.read(body, "$.items[*].id");
        return ids.stream().map(Number::longValue).toList();
    }
}
