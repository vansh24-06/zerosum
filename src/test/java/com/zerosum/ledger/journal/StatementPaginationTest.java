package com.zerosum.ledger.journal;

import com.jayway.jsonpath.JsonPath;
import com.zerosum.ledger.ApiAuth;
import com.zerosum.ledger.TestcontainersConfiguration;
import com.zerosum.ledger.account.Account;
import com.zerosum.ledger.account.AccountService;
import com.zerosum.ledger.common.AccountType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.zerosum.ledger.journal.PostingLine.credit;
import static com.zerosum.ledger.journal.PostingLine.debit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Keyset pagination of statements: GET /accounts/{id}/entries?limit=&cursor=, newest first. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class StatementPaginationTest {

    @Autowired MockMvc mvc;
    @Autowired AccountService accounts;
    @Autowired JournalService journal;
    @Autowired JdbcClient jdbc;

    RequestPostProcessor admin;
    Account cash;
    Account wallet;

    @BeforeEach
    void setUp() throws Exception {
        admin = ApiAuth.admin(mvc);
        String run = UUID.randomUUID().toString().substring(0, 8);
        cash = accounts.open("cash:" + run, "Cash", AccountType.ASSET);
        wallet = accounts.open("wallet:" + run, "Wallet", AccountType.LIABILITY);
    }

    /**
     * 500 entries, read in pages of 37 while another thread keeps posting to the same account. Every one of
     * the 500 must be seen exactly once, newest first: no duplicate, no gap. Entries written during the walk
     * are newer than the first page, so they don't shift later pages (an OFFSET walk would repeat rows here).
     */
    @Test
    void pagingThrough500EntriesSeesEachOnceWhileNewOnesAreWritten() throws Exception {
        for (int i = 1; i <= 500; i++) {
            topUp(i);
        }
        List<Long> before = entryIds();
        assertThat(before).hasSize(500);

        AtomicBoolean writing = new AtomicBoolean(true);
        AtomicInteger written = new AtomicInteger();
        CompletableFuture<Void> writer = CompletableFuture.runAsync(() -> {
            while (writing.get()) {
                topUp(1_000 + written.incrementAndGet());
            }
        });

        List<Long> seen = new ArrayList<>();
        Long cursor = null;
        int pages = 0;
        try {
            do {
                var request = get("/accounts/{id}/entries", wallet.id()).with(admin).param("limit", "37");
                if (cursor != null) {
                    request.param("cursor", cursor.toString());
                }
                String body = mvc.perform(request)
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString();
                List<Number> ids = JsonPath.read(body, "$.entries[*].id");
                ids.forEach(id -> seen.add(id.longValue()));
                Number next = JsonPath.read(body, "$.nextCursor");
                cursor = next == null ? null : next.longValue();
                pages++;
                Thread.sleep(2); // let the writer interleave
            } while (cursor != null);
        } finally {
            writing.set(false);
            writer.join();
        }

        assertThat(written.get()).as("entries written during the walk").isPositive();
        assertThat(new HashSet<>(seen)).as("no duplicates").hasSize(seen.size());
        assertThat(seen).as("newest first").isSortedAccordingTo((a, b) -> Long.compare(b, a));
        // Everything that existed before the walk was seen once (no gaps). The first page may also hold
        // entries written while it was being read: they are newer, so they come first, and only there.
        Set<Long> old = new HashSet<>(before);
        assertThat(seen.stream().filter(old::contains).toList()).isEqualTo(before.reversed());
        assertThat(seen.stream().filter(id -> !old.contains(id)).allMatch(id -> id > before.getLast())).isTrue();
        assertThat(pages).isGreaterThanOrEqualTo(500 / 37);
    }

    @Test
    void defaultPageIs50AndTheLastPageHasNoCursor() throws Exception {
        for (int i = 1; i <= 60; i++) {
            topUp(i);
        }
        List<Long> ids = entryIds();

        String first = mvc.perform(get("/accounts/{id}/entries", wallet.id()).with(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.entries.length()").value(50))
                .andExpect(jsonPath("$.entries[0].id").value(ids.getLast()))      // newest first
                .andExpect(jsonPath("$.nextCursor").value(ids.get(10)))           // id of the 50th newest
                .andReturn().getResponse().getContentAsString();
        Number next = JsonPath.read(first, "$.nextCursor");

        mvc.perform(get("/accounts/{id}/entries", wallet.id()).with(admin).param("cursor", next.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.entries.length()").value(10))
                .andExpect(jsonPath("$.entries[9].id").value(ids.getFirst()))
                .andExpect(jsonPath("$.nextCursor").doesNotExist());
    }

    @Test
    void limitMustBeBetween1And200() throws Exception {
        topUp(1);
        for (String bad : List.of("0", "201", "-1")) {
            mvc.perform(get("/accounts/{id}/entries", wallet.id()).with(admin).param("limit", bad))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(get("/accounts/{id}/entries", wallet.id()).with(admin).param("limit", "200"))
                .andExpect(status().isOk());
        mvc.perform(get("/accounts/{id}/entries", wallet.id()).with(admin).param("cursor", "0"))
                .andExpect(status().isBadRequest());
    }

    private void topUp(long paise) {
        journal.post("top-up", List.of(debit(cash.id(), paise), credit(wallet.id(), paise)));
    }

    private List<Long> entryIds() {
        return jdbc.sql("SELECT id FROM ledger_entries WHERE account_id = ? ORDER BY id")
                .param(wallet.id()).query(Long.class).list();
    }
}
