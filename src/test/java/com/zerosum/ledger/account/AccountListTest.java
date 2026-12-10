package com.zerosum.ledger.account;

import com.jayway.jsonpath.JsonPath;
import com.zerosum.ledger.ApiAuth;
import com.zerosum.ledger.TestcontainersConfiguration;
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

/** GET /accounts: users list their own wallets with balances; admins list anyone's. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class AccountListTest {

    @Autowired MockMvc mvc;
    @Autowired AccountService accounts;
    @Autowired JournalService journal;

    ApiAuth.TestUser alice, bob;
    String run;

    @BeforeEach
    void setUp() throws Exception {
        alice = ApiAuth.newUser(mvc);
        bob = ApiAuth.newUser(mvc);
        run = UUID.randomUUID().toString().substring(0, 8);
    }

    @Test
    void withoutATokenIs401() throws Exception {
        mvc.perform(get("/accounts")).andExpect(status().isUnauthorized());
    }

    @Test
    void aUserCannotListSomeoneElsesAccounts() throws Exception {
        mvc.perform(get("/accounts").with(alice.bearer()).param("ownerUserId", String.valueOf(bob.id())))
                .andExpect(status().isForbidden());
    }

    @Test
    void usersSeeOnlyTheirOwnWalletsWithBalancesAndAdminsSeeAnyones() throws Exception {
        Account cash = accounts.open("cash:" + run, "Cash", AccountType.ASSET);
        Account spending = accounts.open("a1:" + run, "Spending", AccountType.LIABILITY, alice.id());
        Account savings = accounts.open("a2:" + run, "Savings", AccountType.LIABILITY, alice.id());
        accounts.open("b1:" + run, "Bob's", AccountType.LIABILITY, bob.id());
        journal.post("top-up", List.of(debit(cash.id(), 12_345), credit(spending.id(), 12_345)));

        // Asking for yourself by id is the same as asking for nothing.
        for (var request : List.of(get("/accounts"), get("/accounts").param("ownerUserId", "" + alice.id()))) {
            mvc.perform(request.with(alice.bearer()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items.length()").value(2))
                    .andExpect(jsonPath("$.items[0].id").value(savings.id()))      // newest first
                    .andExpect(jsonPath("$.items[0].balancePaise").value(0))
                    .andExpect(jsonPath("$.items[1].id").value(spending.id()))
                    .andExpect(jsonPath("$.items[1].balancePaise").value(12_345)) // wallet's normal sense
                    .andExpect(jsonPath("$.items[1].ownerUserId").value(alice.id()))
                    .andExpect(jsonPath("$.nextCursor").doesNotExist());
        }

        var admin = ApiAuth.admin(mvc);
        mvc.perform(get("/accounts").with(admin).param("ownerUserId", "" + bob.id()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].name").value("Bob's"));
        // No filter: every account, system accounts included; the cash account was opened last but two.
        String all = mvc.perform(get("/accounts").with(admin).param("limit", "200"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        List<Number> ids = JsonPath.read(all, "$.items[*].id");
        assertThat(ids.stream().map(Number::longValue)).contains(cash.id(), spending.id(), savings.id());
    }

    @Test
    void pagesWalkEveryAccountOnceNewestFirst() throws Exception {
        List<Long> opened = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            opened.add(accounts.open("p" + i + ":" + run, "W" + i, AccountType.LIABILITY, alice.id()).id());
        }

        List<Long> seen = new ArrayList<>();
        List<Integer> sizes = new ArrayList<>();
        Number cursor = null;
        do {
            var request = get("/accounts").with(alice.bearer()).param("limit", "3");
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
        assertThat(seen).isEqualTo(opened.reversed());

        mvc.perform(get("/accounts").with(alice.bearer())).andExpect(jsonPath("$.items.length()").value(7));
        for (String bad : List.of("0", "201")) {
            mvc.perform(get("/accounts").with(alice.bearer()).param("limit", bad))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(get("/accounts").with(alice.bearer()).param("cursor", "0"))
                .andExpect(status().isBadRequest());
    }
}
