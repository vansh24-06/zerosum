package com.zerosum.ledger.reconciliation;

import com.jayway.jsonpath.JsonPath;
import com.zerosum.ledger.ApiAuth;
import com.zerosum.ledger.TestcontainersConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * GET /reconciliations: admin-only list of reconciled days, newest first. Runs are written straight into the
 * results tables (the endpoint only reads them), in 1991-1992 so they never meet Phase5's 2024+ days.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class ReconciliationListTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;

    @Test
    void withoutATokenIs401() throws Exception {
        mvc.perform(get("/reconciliations")).andExpect(status().isUnauthorized());
    }

    @Test
    void aPlainUserIs403() throws Exception {
        mvc.perform(get("/reconciliations").with(ApiAuth.newUser(mvc).bearer())).andExpect(status().isForbidden());
    }

    @Test
    void listsCountsForEachDayNewestFirst() throws Exception {
        LocalDate older = LocalDate.of(1992, 6, 1);
        LocalDate newer = LocalDate.of(1992, 6, 2);
        run(older);
        run(newer);
        exception(newer, 1, "T1", 500L);
        exception(newer, 2, "T2", 700L);

        mvc.perform(get("/reconciliations").with(ApiAuth.admin(mvc)).param("cursor", "1992-06-03").param("limit", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].businessDate").value("1992-06-02"))
                .andExpect(jsonPath("$.items[0].exceptionCount").value(2))
                .andExpect(jsonPath("$.items[0].matchCount").value(0))
                .andExpect(jsonPath("$.items[0].fileName").value("settlement-1992-06-02.csv"))
                .andExpect(jsonPath("$.items[0].runCount").value(1))
                .andExpect(jsonPath("$.items[1].businessDate").value("1992-06-01"))
                .andExpect(jsonPath("$.items[1].exceptionCount").value(0));
    }

    @Test
    void pagesWalkEveryDayOnceNewestFirst() throws Exception {
        List<String> days = new ArrayList<>();
        for (int d = 1; d <= 5; d++) {
            LocalDate day = LocalDate.of(1991, 3, d);
            run(day);
            days.addFirst(day.toString());
        }
        var admin = ApiAuth.admin(mvc);

        List<String> seen = new ArrayList<>();
        List<Integer> sizes = new ArrayList<>();
        String cursor = "1992-01-01"; // only this test's 1991 days lie before it
        do {
            String body = mvc.perform(get("/reconciliations").with(admin).param("limit", "2").param("cursor", cursor))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            List<String> dates = JsonPath.read(body, "$.items[*].businessDate");
            sizes.add(dates.size());
            seen.addAll(dates);
            cursor = JsonPath.read(body, "$.nextCursor");
        } while (cursor != null);

        assertThat(sizes).containsExactly(2, 2, 1);
        assertThat(seen).isEqualTo(days);
        mvc.perform(get("/reconciliations").with(admin).param("limit", "0")).andExpect(status().isBadRequest());
        mvc.perform(get("/reconciliations").with(admin).param("cursor", "yesterday"))
                .andExpect(status().isBadRequest());
    }

    private void run(LocalDate day) {
        jdbc.sql("""
                        INSERT INTO reconciliation_runs (business_date, file_name, file_sha256, ledger_count, file_count)
                        VALUES (?, ?, 'test', 0, 0)
                        """)
                .params(day, "settlement-" + day + ".csv").update();
    }

    private void exception(LocalDate day, int fileLine, String reference, long fileAmount) {
        jdbc.sql("""
                        INSERT INTO reconciliation_exceptions (business_date, type, reference, file_line, file_amount_paise)
                        VALUES (?, 'MISSING_IN_LEDGER', ?, ?, ?)
                        """)
                .params(day, reference, fileLine, fileAmount).update();
    }
}
