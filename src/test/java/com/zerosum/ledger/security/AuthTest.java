package com.zerosum.ledger.security;

import com.zerosum.ledger.ApiAuth;
import com.zerosum.ledger.ApiAuth.TestUser;
import com.zerosum.ledger.TestcontainersConfiguration;
import com.zerosum.ledger.account.AccountService;
import com.zerosum.ledger.common.AccountType;
import com.zerosum.ledger.journal.JournalService;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static com.zerosum.ledger.journal.PostingLine.credit;
import static com.zerosum.ledger.journal.PostingLine.debit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Hardening proof for login and authorization: no token or a bad token is 401, the wrong user or role
 * is 403 and moves no money, and the right user succeeds. Every token here is real (signed at login),
 * except the forged ones built to be rejected.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class AuthTest {

    @Autowired MockMvc mvc;
    @Autowired AccountService accounts;
    @Autowired JournalService journal;
    @Autowired JwtEncoder realEncoder;
    @Autowired JdbcClient jdbc;

    TestUser alice, mallory;
    long aliceWallet, malloryWallet, cash;

    @BeforeEach
    void setUp() throws Exception {
        alice = ApiAuth.newUser(mvc);
        mallory = ApiAuth.newUser(mvc);
        String run = UUID.randomUUID().toString();
        cash = accounts.open("cash:" + run, "Cash", AccountType.ASSET).id();
        aliceWallet = accounts.open("alice:" + run, "Alice", AccountType.LIABILITY, alice.id()).id();
        malloryWallet = accounts.open("mallory:" + run, "Mallory", AccountType.LIABILITY, mallory.id()).id();
        journal.post("top-up", List.of(debit(cash, 1_000), credit(aliceWallet, 1_000)));
    }

    // ---- 401: who are you? ----

    @Test
    void noTokenIs401() throws Exception {
        mvc.perform(get("/accounts/{id}/balance", aliceWallet)).andExpect(status().isUnauthorized());
        transfer(null, aliceWallet, malloryWallet, 100).andExpect(status().isUnauthorized());
        mvc.perform(post("/ledger-transactions").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
        assertThat(balance(aliceWallet)).isEqualTo(1_000);
    }

    @Test
    void badTokensAre401() throws Exception {
        long now = Instant.now().getEpochSecond();
        String garbage = "not.a.jwt";
        String expired = sign(realEncoder, alice.id(), "USER", "zerosum", now - 3_600, now - 1_800);
        String wrongIssuer = sign(realEncoder, alice.id(), "USER", "someone-else", now, now + 600);
        // Signed with a key the server doesn't know: claims ADMIN, but the signature gives it away.
        JwtEncoder forger = NimbusJwtEncoder.withSecretKey(
                new SecretKeySpec(UUID.randomUUID().toString().repeat(2).getBytes(), "HmacSHA256")).build();
        String forged = sign(forger, alice.id(), "ADMIN", "zerosum", now, now + 600);
        // An unsigned token ("alg": "none") with real claims must never be accepted.
        String claims = alice.token().split("\\.")[1];
        String unsigned = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8)) + "." + claims + ".";

        for (String token : List.of(garbage, expired, wrongIssuer, forged, unsigned)) {
            mvc.perform(get("/accounts/{id}/balance", aliceWallet).with(ApiAuth.bearer(token)))
                    .andExpect(status().isUnauthorized());
        }
    }

    @Test
    void wrongPasswordAndUnknownUserAreBoth401WithTheSameMessage() throws Exception {
        for (String body : List.of(ApiAuth.credentials(alice.username(), "wrong-password"),
                ApiAuth.credentials("nobody-" + UUID.randomUUID().toString().substring(0, 8), "whatever-pw"))) {
            mvc.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.detail").value("Invalid username or password"));
        }
    }

    // ---- 403: you're known, but not allowed ----

    @Test
    void cannotMoveMoneyFromSomeoneElsesAccount() throws Exception {
        transfer(mallory.bearer(), aliceWallet, malloryWallet, 1_000)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("You can only move money from your own accounts"));
        // A system account has no owner, so nobody can spend it through /transfers, not even an admin.
        transfer(ApiAuth.admin(mvc), cash, malloryWallet, 1).andExpect(status().isForbidden());

        assertThat(balance(aliceWallet)).isEqualTo(1_000);
        assertThat(balance(malloryWallet)).isZero();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM transfers WHERE from_account_id = ?").param(aliceWallet)
                .query(Long.class).single()).isZero();
    }

    @Test
    void cannotReadSomeoneElsesAccountOrTransfer() throws Exception {
        mvc.perform(get("/accounts/{id}/balance", aliceWallet).with(mallory.bearer())).andExpect(status().isForbidden());
        mvc.perform(get("/accounts/{id}/entries", aliceWallet).with(mallory.bearer())).andExpect(status().isForbidden());
        mvc.perform(get("/accounts/{id}", aliceWallet).with(mallory.bearer())).andExpect(status().isForbidden());

        long id = createdId(transfer(alice.bearer(), aliceWallet, malloryWallet, 100));
        TestUser stranger = ApiAuth.newUser(mvc);
        mvc.perform(get("/transfers/{id}", id).with(stranger.bearer())).andExpect(status().isForbidden());
        mvc.perform(get("/transfers/{id}/events", id).with(stranger.bearer())).andExpect(status().isForbidden());
        // Both parties may see it.
        mvc.perform(get("/transfers/{id}", id).with(alice.bearer())).andExpect(status().isOk());
        mvc.perform(get("/transfers/{id}", id).with(mallory.bearer())).andExpect(status().isOk());
    }

    @Test
    void adminOnlyOperationsAre403ForUsers() throws Exception {
        mvc.perform(post("/ledger-transactions").with(alice.bearer()).contentType(MediaType.APPLICATION_JSON)
                        .content(mint(aliceWallet)))
                .andExpect(status().isForbidden());
        long id = createdId(transfer(alice.bearer(), aliceWallet, malloryWallet, 100, true));
        mvc.perform(post("/transfers/{id}/complete", id).with(alice.bearer())).andExpect(status().isForbidden());
        mvc.perform(post("/reconciliations/2026-01-01").with(alice.bearer())).andExpect(status().isForbidden());
        openAccount(alice.bearer(), "ASSET", null).andExpect(status().isForbidden());
        openAccount(alice.bearer(), "LIABILITY", mallory.id()).andExpect(status().isForbidden());

        assertThat(balance(aliceWallet)).isEqualTo(900);   // only the hold moved money
        assertThat(balance(malloryWallet)).isZero();
    }

    // ---- success ----

    @Test
    void ownerCanTransferAndAdminCanSettle() throws Exception {
        transfer(alice.bearer(), aliceWallet, malloryWallet, 400).andExpect(status().isCreated());
        long held = createdId(transfer(alice.bearer(), aliceWallet, malloryWallet, 100, true));
        mvc.perform(post("/transfers/{id}/complete", held).with(ApiAuth.admin(mvc)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("COMPLETED"));

        mvc.perform(get("/accounts/{id}/balance", aliceWallet).with(alice.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.balancePaise").value(500));
        mvc.perform(get("/accounts/{id}/balance", malloryWallet).with(mallory.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.balancePaise").value(500));
    }

    @Test
    void usersOpenOwnWalletsAndAdminsOpenAnything() throws Exception {
        openAccount(alice.bearer(), "LIABILITY", null)
                .andExpect(status().isCreated()).andExpect(jsonPath("$.ownerUserId").value(alice.id()));
        RequestPostProcessor admin = ApiAuth.admin(mvc);
        openAccount(admin, "ASSET", null)
                .andExpect(status().isCreated()).andExpect(jsonPath("$.ownerUserId").isEmpty());
        openAccount(admin, "LIABILITY", mallory.id())
                .andExpect(status().isCreated()).andExpect(jsonPath("$.ownerUserId").value(mallory.id()));
    }

    @Test
    void passwordsAreStoredAsBcryptHashes() {
        String hash = jdbc.sql("SELECT password_hash FROM users WHERE id = ?").param(alice.id())
                .query(String.class).single();
        assertThat(hash).startsWith("$2a$10$").doesNotContain(alice.username());
    }

    @Test
    void registrationRejectsDuplicatesAndWeakInput() throws Exception {
        mvc.perform(post("/auth/register").contentType(MediaType.APPLICATION_JSON)
                .content(ApiAuth.credentials(alice.username().toUpperCase(), "another-password")))
                .andExpect(status().isConflict());
        mvc.perform(post("/auth/register").contentType(MediaType.APPLICATION_JSON)
                .content(ApiAuth.credentials("shortpw-user", "short"))).andExpect(status().isBadRequest());
    }

    @Test
    void ownerCannotBeChangedInTheDatabase() {
        assertThatThrownBy(() -> jdbc.sql(
                        "UPDATE accounts SET owner_user_id = ? WHERE id = ?")
                        .param(mallory.id()).param(aliceWallet).update())
                .hasMessageContaining("owner cannot change");
    }

    // ---- helpers ----

    private ResultActions transfer(RequestPostProcessor who, long from, long to, long paise) throws Exception {
        return transfer(who, from, to, paise, false);
    }

    private ResultActions transfer(RequestPostProcessor who, long from, long to, long paise, boolean hold)
            throws Exception {
        var request = post("/transfers").header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON).content("""
                        {"fromAccountId": %d, "toAccountId": %d, "amountPaise": %d, "description": "x", "hold": %s}
                        """.formatted(from, to, paise, hold));
        return mvc.perform(who == null ? request : request.with(who));
    }

    private ResultActions openAccount(RequestPostProcessor who, String type, Long owner) throws Exception {
        return mvc.perform(post("/accounts").with(who).contentType(MediaType.APPLICATION_JSON).content("""
                {"code": "acct-%s", "name": "x", "type": "%s", "ownerUserId": %s}
                """.formatted(UUID.randomUUID(), type, owner)));
    }

    private static long createdId(ResultActions result) throws Exception {
        String json = result.andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(json, "$.id")).longValue();
    }

    private String mint(long wallet) {
        return """
                {"description": "free money", "lines": [
                  {"accountId": %d, "direction": "DEBIT", "amountPaise": 1000000},
                  {"accountId": %d, "direction": "CREDIT", "amountPaise": 1000000}]}
                """.formatted(cash, wallet);
    }

    private long balance(long account) {
        return accounts.balanceOf(account).balancePaise();
    }

    private static String sign(JwtEncoder encoder, long userId, String role, String issuer, long iat, long exp) {
        JwtClaimsSet claims = JwtClaimsSet.builder().issuer(issuer).subject(Long.toString(userId))
                .claim("roles", List.of(role))
                .issuedAt(Instant.ofEpochSecond(iat)).expiresAt(Instant.ofEpochSecond(exp)).build();
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
    }
}
