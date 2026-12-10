package com.zerosum.ledger.risk;

import com.jayway.jsonpath.JsonPath;
import com.zerosum.ledger.ApiAuth;
import com.zerosum.ledger.ApiAuth.TestUser;
import com.zerosum.ledger.account.AccountService;
import com.zerosum.ledger.common.AccountType;
import com.zerosum.ledger.journal.JournalService;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.util.List;
import java.util.UUID;

import static com.zerosum.ledger.journal.PostingLine.credit;
import static com.zerosum.ledger.journal.PostingLine.debit;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Helpers for the risk tests: users, funded wallets, transfers through the real HTTP API, and reads of the
 * ledger and of risk_decisions. Each subclass declares its own {@code @SpringBootTest(properties = ...)} with
 * only the rule it tests set tight; the test config keeps the others out of the way.
 */
abstract class RiskTestSupport {

    @Autowired MockMvc mvc;
    @Autowired AccountService accounts;
    @Autowired JournalService journal;
    @Autowired JdbcClient jdbc;

    long cash;
    String run;

    @BeforeEach
    void setUpCash() {
        run = UUID.randomUUID().toString().substring(0, 8);
        cash = accounts.open("cash:" + run, "Cash", AccountType.ASSET).id();
    }

    TestUser user() throws Exception {
        return ApiAuth.newUser(mvc);
    }

    /** A wallet owned by {@code owner}, topped up with {@code paise} from cash (0: left empty). */
    long wallet(TestUser owner, long paise) {
        long id = accounts.open("w:" + UUID.randomUUID(), "wallet", AccountType.LIABILITY, owner.id()).id();
        if (paise > 0) {
            journal.post("top-up", List.of(debit(cash, paise), credit(id, paise)));
        }
        return id;
    }

    ResultActions send(TestUser payer, long from, long to, long paise) throws Exception {
        return send(payer, from, to, paise, UUID.randomUUID().toString());
    }

    ResultActions send(TestUser payer, long from, long to, long paise, String key) throws Exception {
        return send(payer, from, to, paise, key, false);
    }

    /** {@code hold}: start the transfer as PENDING (the money leaves the payer now, into transfers-in-flight). */
    ResultActions send(TestUser payer, long from, long to, long paise, String key, boolean hold) throws Exception {
        return mvc.perform(post("/transfers").with(payer.bearer())
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"fromAccountId": %d, "toAccountId": %d, "amountPaise": %d, "description": "risk test",
                         "hold": %b}
                        """.formatted(from, to, paise, hold)));
    }

    /** Starts a hold and returns the transfer id. */
    long holdOk(TestUser payer, long from, long to, long paise) throws Exception {
        String json = send(payer, from, to, paise, UUID.randomUUID().toString(), true)
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(json, "$.id")).longValue();
    }

    /** Sends and expects 201. Returns the transfer id. */
    long sendOk(TestUser payer, long from, long to, long paise) throws Exception {
        String json = send(payer, from, to, paise).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(json, "$.id")).longValue();
    }

    /** Sends and expects 422 with this reason code. Returns the response body. */
    String sendRefused(TestUser payer, long from, long to, long paise, RiskRule rule) throws Exception {
        return send(payer, from, to, paise)
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value(rule.name()))
                .andReturn().getResponse().getContentAsString();
    }

    static String detail(String problemJson) {
        return JsonPath.read(problemJson, "$.detail");
    }

    long ledgerEntries(long account) {
        return jdbc.sql("SELECT COUNT(*) FROM ledger_entries WHERE account_id = ?").param(account)
                .query(Long.class).single();
    }

    long transfersFrom(long account) {
        return jdbc.sql("SELECT COUNT(*) FROM transfers WHERE from_account_id = ?").param(account)
                .query(Long.class).single();
    }

    long balance(long account) {
        return accounts.balanceOf(account).balancePaise();
    }

    List<RiskDecision> decisionsFrom(long account) {
        return jdbc.sql("SELECT * FROM risk_decisions WHERE from_account_id = ? ORDER BY id").param(account)
                .query((rs, n) -> new RiskDecision(rs.getLong("id"), rs.getObject("user_id", Long.class),
                        rs.getLong("from_account_id"), rs.getLong("to_account_id"), rs.getLong("amount_paise"),
                        rs.getString("idempotency_key"), RiskRule.valueOf(rs.getString("rule")),
                        rs.getString("reason"), null))
                .list();
    }
}
