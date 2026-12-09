package com.zerosum.ledger.transfer;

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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.util.List;
import java.util.UUID;

import static com.zerosum.ledger.journal.PostingLine.credit;
import static com.zerosum.ledger.journal.PostingLine.debit;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class TransferApiTest {

    @Autowired MockMvc mvc;
    @Autowired AccountService accounts;
    @Autowired JournalService journal;

    long alice, bob;
    ApiAuth.TestUser aliceUser, bobUser;
    String key;

    @BeforeEach
    void setUp() throws Exception {
        key = UUID.randomUUID().toString();
        aliceUser = ApiAuth.newUser(mvc);
        bobUser = ApiAuth.newUser(mvc);
        long cash = accounts.open("cash:" + key, "Cash", AccountType.ASSET).id();
        alice = accounts.open("alice:" + key, "Alice", AccountType.LIABILITY, aliceUser.id()).id();
        bob = accounts.open("bob:" + key, "Bob", AccountType.LIABILITY, bobUser.id()).id();
        journal.post("top-up", List.of(debit(cash, 1_000), credit(alice, 1_000)));
    }

    @Test
    void createReplayConflictAndRead() throws Exception {
        send(key, 400).andExpect(status().isCreated())
                .andExpect(header().string("Idempotency-Replayed", "false"))
                .andExpect(jsonPath("$.amountPaise").value(400));
        String body = send(key, 400).andExpect(status().isOk())
                .andExpect(header().string("Idempotency-Replayed", "true"))
                .andReturn().getResponse().getContentAsString();
        send(key, 500).andExpect(status().isUnprocessableContent());

        long id = ((Number) com.jayway.jsonpath.JsonPath.read(body, "$.id")).longValue();
        mvc.perform(get("/transfers/{id}", id).with(aliceUser.bearer())).andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotencyKey").value(key));
        mvc.perform(get("/accounts/{id}/balance", bob).with(bobUser.bearer())).andExpect(jsonPath("$.balancePaise").value(400));
    }

    @Test
    void insufficientFundsIs422() throws Exception {
        send(key, 1_001).andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.detail").value("Insufficient funds in account " + alice));
    }

    @Test
    void badRequestsAre400() throws Exception {
        mvc.perform(post("/transfers").with(aliceUser.bearer()).contentType(MediaType.APPLICATION_JSON)
                        .content(body(100)))
                .andExpect(status().isBadRequest());
        send(" ", 100).andExpect(status().isBadRequest());
        send("k".repeat(256), 100).andExpect(status().isBadRequest());
        send(key, 0).andExpect(status().isBadRequest());
    }

    @Test
    void unknownTransferIs404() throws Exception {
        mvc.perform(get("/transfers/{id}", 987_654_321L).with(aliceUser.bearer())).andExpect(status().isNotFound());
    }

    private ResultActions send(String idempotencyKey, long paise) throws Exception {
        return mvc.perform(post("/transfers").with(aliceUser.bearer()).header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON).content(body(paise)));
    }

    private String body(long paise) {
        return """
                {"fromAccountId": %d, "toAccountId": %d, "amountPaise": %d, "description": "lunch"}
                """.formatted(alice, bob, paise);
    }
}
