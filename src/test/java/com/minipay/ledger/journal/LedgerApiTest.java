package com.minipay.ledger.journal;

import com.minipay.ledger.TestcontainersConfiguration;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The same Phase 1 behaviour, exercised through the HTTP API (JSON in, JSON out). */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class LedgerApiTest {

    @Autowired MockMvc mvc;

    @Test
    void openAccountsPostAndReadBalance() throws Exception {
        long cash = open("ASSET");
        long wallet = open("LIABILITY");

        mvc.perform(post("/ledger-transactions").contentType(MediaType.APPLICATION_JSON).content("""
                        {"description": "top-up",
                         "lines": [{"accountId": %d, "direction": "DEBIT",  "amountPaise": 12345},
                                   {"accountId": %d, "direction": "CREDIT", "amountPaise": 12345}]}
                        """.formatted(cash, wallet)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.entries.length()").value(2));

        mvc.perform(get("/accounts/{id}/balance", wallet))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balancePaise").value(12345))
                .andExpect(jsonPath("$.display").value("₹123.45"));

        mvc.perform(get("/accounts/{id}/entries", wallet))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].direction").value("CREDIT"));
    }

    @Test
    void unbalancedPostingReturns422() throws Exception {
        long cash = open("ASSET");
        long wallet = open("LIABILITY");

        mvc.perform(post("/ledger-transactions").contentType(MediaType.APPLICATION_JSON).content("""
                        {"description": "bad",
                         "lines": [{"accountId": %d, "direction": "DEBIT",  "amountPaise": 100},
                                   {"accountId": %d, "direction": "CREDIT", "amountPaise": 99}]}
                        """.formatted(cash, wallet)))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.detail").value("Unbalanced posting: debits=100 credits=99"));
    }

    @Test
    void negativeAmountIsA400() throws Exception {
        long cash = open("ASSET");
        long wallet = open("LIABILITY");

        mvc.perform(post("/ledger-transactions").contentType(MediaType.APPLICATION_JSON).content("""
                        {"description": "neg",
                         "lines": [{"accountId": %d, "direction": "DEBIT",  "amountPaise": -100},
                                   {"accountId": %d, "direction": "CREDIT", "amountPaise": -100}]}
                        """.formatted(cash, wallet)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void unknownAccountIs404() throws Exception {
        mvc.perform(get("/accounts/{id}/balance", 987_654_321L)).andExpect(status().isNotFound());
    }

    @Test
    void duplicateAccountCodeIs409() throws Exception {
        String body = """
                {"code": "dup-%s", "name": "x", "type": "ASSET"}""".formatted(UUID.randomUUID());
        mvc.perform(post("/accounts").contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isCreated());
        mvc.perform(post("/accounts").contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isConflict());
    }

    private long open(String type) throws Exception {
        String json = mvc.perform(post("/accounts").contentType(MediaType.APPLICATION_JSON).content("""
                        {"code": "%s-%s", "name": "test", "type": "%s"}
                        """.formatted(type, UUID.randomUUID(), type)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(json, "$.id")).longValue();
    }
}
