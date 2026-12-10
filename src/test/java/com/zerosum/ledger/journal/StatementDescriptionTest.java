package com.zerosum.ledger.journal;

import com.jayway.jsonpath.JsonPath;
import com.zerosum.ledger.ApiAuth;
import com.zerosum.ledger.TestcontainersConfiguration;
import com.zerosum.ledger.account.AccountService;
import com.zerosum.ledger.common.AccountType;
import com.zerosum.ledger.transfer.TransferCommand;
import com.zerosum.ledger.transfer.TransferService;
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

/** Statement lines carry their transaction's description; every field they had before is unchanged. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class StatementDescriptionTest {

    @Autowired MockMvc mvc;
    @Autowired AccountService accounts;
    @Autowired JournalService journal;
    @Autowired TransferService transfers;

    ApiAuth.TestUser alice, bob;
    long cash, aliceWallet, bobWallet;

    @BeforeEach
    void setUp() throws Exception {
        String run = UUID.randomUUID().toString().substring(0, 8);
        alice = ApiAuth.newUser(mvc);
        bob = ApiAuth.newUser(mvc);
        cash = accounts.open("cash:" + run, "Cash", AccountType.ASSET).id();
        aliceWallet = accounts.open("alice:" + run, "Alice", AccountType.LIABILITY, alice.id()).id();
        bobWallet = accounts.open("bob:" + run, "Bob", AccountType.LIABILITY, bob.id()).id();
    }

    @Test
    void withoutATokenIs401() throws Exception {
        mvc.perform(get("/accounts/{id}/entries", aliceWallet)).andExpect(status().isUnauthorized());
    }

    @Test
    void someoneElsesStatementIs403() throws Exception {
        mvc.perform(get("/accounts/{id}/entries", aliceWallet).with(bob.bearer())).andExpect(status().isForbidden());
    }

    @Test
    void eachLineHasItsTransactionsDescription() throws Exception {
        LedgerTransaction topUp = journal.post("top-up from bank",
                List.of(debit(cash, 10_000), credit(aliceWallet, 10_000)));
        transfers.transfer(alice.id(), UUID.randomUUID().toString(),
                new TransferCommand(aliceWallet, bobWallet, 2_500, "dinner", false));

        mvc.perform(get("/accounts/{id}/entries", aliceWallet).with(alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.entries.length()").value(2))
                .andExpect(jsonPath("$.entries[0].description").value("dinner"))
                .andExpect(jsonPath("$.entries[0].direction").value("DEBIT"))
                .andExpect(jsonPath("$.entries[0].amountPaise").value(2_500))
                .andExpect(jsonPath("$.entries[1].description").value("top-up from bank"))
                // The fields statements had before are all still there, with the same values.
                .andExpect(jsonPath("$.entries[1].id").value(topUp.entries().get(1).id()))
                .andExpect(jsonPath("$.entries[1].transactionId").value(topUp.id()))
                .andExpect(jsonPath("$.entries[1].accountId").value(aliceWallet))
                .andExpect(jsonPath("$.entries[1].direction").value("CREDIT"))
                .andExpect(jsonPath("$.entries[1].amountPaise").value(10_000))
                .andExpect(jsonPath("$.entries[1].createdAt").exists())
                .andExpect(jsonPath("$.nextCursor").doesNotExist());
    }

    @Test
    void descriptionsFollowTheirLinesAcrossPages() throws Exception {
        List<String> posted = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            posted.add("payment " + i);
            journal.post("payment " + i, List.of(debit(cash, i), credit(aliceWallet, i)));
        }

        List<String> seen = new ArrayList<>();
        Number cursor = null;
        do {
            var request = get("/accounts/{id}/entries", aliceWallet).with(alice.bearer()).param("limit", "2");
            if (cursor != null) {
                request.param("cursor", cursor.toString());
            }
            String body = mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            List<String> descriptions = JsonPath.read(body, "$.entries[*].description");
            List<Number> amounts = JsonPath.read(body, "$.entries[*].amountPaise");
            for (int i = 0; i < descriptions.size(); i++) {
                assertThat(descriptions.get(i)).isEqualTo("payment " + amounts.get(i)); // right line, right text
            }
            seen.addAll(descriptions);
            cursor = JsonPath.read(body, "$.nextCursor");
        } while (cursor != null);

        assertThat(seen).isEqualTo(posted.reversed());
    }
}
