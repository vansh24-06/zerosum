package com.zerosum.ledger.risk;

import com.zerosum.ledger.ApiAuth;
import com.zerosum.ledger.ApiAuth.TestUser;
import com.zerosum.ledger.TestcontainersConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Phase 7 item 7: every risk admin endpoint is 401 without a valid token and 403 for a plain user, and a
 * refused call changes nothing: no switch event is written. Only an admin gets through.
 */
@SpringBootTest(properties = {"ledger.outbox.enabled=false", "ledger.transfers.hold-expiry.enabled=false"})
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class RiskAdminAuthTest extends RiskTestSupport {

    record Endpoint(HttpMethod method, String path) {
    }

    private List<Endpoint> endpoints(long wallet) {
        return List.of(
                new Endpoint(HttpMethod.GET, "/admin/risk-decisions"),
                new Endpoint(HttpMethod.GET, "/admin/risk/status"),
                new Endpoint(HttpMethod.POST, "/admin/wallets/" + wallet + "/freeze"),
                new Endpoint(HttpMethod.POST, "/admin/wallets/" + wallet + "/unfreeze"),
                new Endpoint(HttpMethod.POST, "/admin/transfers/pause"),
                new Endpoint(HttpMethod.POST, "/admin/transfers/resume"));
    }

    @Test
    void noTokenOrABadTokenIs401() throws Exception {
        long wallet = wallet(user(), 0);
        for (Endpoint e : endpoints(wallet)) {
            mvc.perform(call(e)).andExpect(status().isUnauthorized());
            mvc.perform(call(e).with(ApiAuth.bearer("not-a-jwt"))).andExpect(status().isUnauthorized());
        }
        assertNoSwitchEvents();
    }

    @Test
    void aUserIs403EvenForTheirOwnWallet() throws Exception {
        TestUser alice = user();
        long own = wallet(alice, 0);
        for (Endpoint e : endpoints(own)) {
            mvc.perform(call(e).with(alice.bearer())).andExpect(status().isForbidden());
        }
        assertNoSwitchEvents();
    }

    @Test
    void anAdminGetsThrough() throws Exception {
        long wallet = wallet(user(), 0);
        RequestPostProcessor admin = ApiAuth.admin(mvc);
        for (Endpoint e : endpoints(wallet)) {
            mvc.perform(call(e).with(admin)).andExpect(status().isOk());
        }
        // freeze, unfreeze; pause, resume
        assertThat(count("SELECT COUNT(*) FROM wallet_freeze_events WHERE account_id = " + wallet)).isEqualTo(2);
    }

    private MockHttpServletRequestBuilder call(Endpoint e) {
        MockHttpServletRequestBuilder builder = request(e.method(), e.path());
        return e.method() == HttpMethod.POST
                ? builder.contentType(MediaType.APPLICATION_JSON).content("{\"reason\": \"auth test\"}")
                : builder;
    }

    private void assertNoSwitchEvents() {
        assertThat(count("SELECT COUNT(*) FROM wallet_freeze_events WHERE reason = 'auth test'")).isZero();
        assertThat(count("SELECT COUNT(*) FROM transfer_switch_events WHERE reason = 'auth test'")).isZero();
    }

    private long count(String sql) {
        return jdbc.sql(sql).query(Long.class).single();
    }
}
