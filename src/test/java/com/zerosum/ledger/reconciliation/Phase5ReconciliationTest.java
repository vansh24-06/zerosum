package com.zerosum.ledger.reconciliation;

import com.zerosum.ledger.ApiAuth;
import com.zerosum.ledger.TestcontainersConfiguration;
import com.zerosum.ledger.account.Account;
import com.zerosum.ledger.account.AccountService;
import com.zerosum.ledger.common.AccountType;
import com.zerosum.ledger.common.NotFoundException;
import com.zerosum.ledger.journal.JournalService;
import com.zerosum.ledger.reconciliation.Reconciler.Match;
import com.zerosum.ledger.reconciliation.Reconciler.Mismatch;
import com.zerosum.ledger.transfer.TransferCommand;
import com.zerosum.ledger.transfer.TransferService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static com.zerosum.ledger.journal.PostingLine.credit;
import static com.zerosum.ledger.journal.PostingLine.debit;
import static com.zerosum.ledger.reconciliation.ExceptionType.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Phase 5 proof: every kind of mismatch is found, and rerunning a day is safe. Most files are written by
 * hand, because the generator reads the ledger with the same query as the job. Each test has its own day.
 */
@SpringBootTest(properties = {"ledger.outbox.enabled=false", "ledger.reconciliation.enabled=false"})
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
@Timeout(120)
class Phase5ReconciliationTest {

    private static final AtomicInteger NEXT_DAY = new AtomicInteger();

    @TempDir static Path dir;

    @DynamicPropertySource
    static void settlementDir(DynamicPropertyRegistry registry) {
        registry.add("ledger.settlement.dir", () -> dir.toString());
    }

    @Autowired ReconciliationService service;
    @Autowired ReconciliationRepository repository;
    @Autowired SettlementFileGenerator generator;
    @Autowired TransferService transfers;
    @Autowired AccountService accounts;
    @Autowired JournalService journal;
    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired MockMvc mvc;

    LocalDate day;
    Account alice, bob;

    @BeforeEach
    void setUp() {
        day = LocalDate.of(2024, 1, 1).plusDays(2L * NEXT_DAY.getAndIncrement());
        String run = UUID.randomUUID().toString();
        Account cash = accounts.open("cash:" + run, "Cash", AccountType.ASSET);
        alice = accounts.open("alice:" + run, "Alice", AccountType.LIABILITY);
        bob = accounts.open("bob:" + run, "Bob", AccountType.LIABILITY);
        journal.post("top-up", List.of(debit(cash.id(), 100_000), credit(alice.id(), 100_000)));
    }

    // ---- each mismatch type ----

    @Test
    void identicalFileMatchesEverything() throws Exception {
        long a = pay(100), b = pay(200);
        file(payment(b) + ",200", payment(a) + ",100");

        ReconciliationReport r = service.run(day);
        assertThat(r.exceptions()).isEmpty();
        assertThat(r.matches()).containsExactly(
                new Match(payment(b), event(b), 2, 200), new Match(payment(a), event(a), 3, 100));
        assertThat(r.ledgerCount()).isEqualTo(2);
        assertThat(r.fileCount()).isEqualTo(2);
    }

    @Test
    void transactionMissingFromTheFile() throws Exception {
        long a = pay(100), b = pay(200);
        file(payment(a) + ",100");

        ReconciliationReport r = service.run(day);
        assertThat(r.exceptions()).containsExactly(
                new Mismatch(MISSING_IN_FILE, payment(b), event(b), null, 200L, null));
        assertThat(r.matches()).extracting(Match::reference).containsExactly(payment(a));
    }

    @Test
    void transactionMissingFromTheLedger() throws Exception {
        long a = pay(100);
        file(payment(a) + ",100", "UNKNOWN-1,700");

        ReconciliationReport r = service.run(day);
        assertThat(r.exceptions()).containsExactly(
                new Mismatch(MISSING_IN_LEDGER, "UNKNOWN-1", null, 3, null, 700L));
        assertThat(r.matches()).hasSize(1);
    }

    @Test
    void wrongAmount() throws Exception {
        long a = pay(100), b = pay(200);
        file(payment(a) + ",101", payment(b) + ",200"); // one paisa is enough

        ReconciliationReport r = service.run(day);
        assertThat(r.exceptions()).containsExactly(
                new Mismatch(AMOUNT_MISMATCH, payment(a), event(a), 2, 100L, 101L));
        assertThat(r.matches()).extracting(Match::reference).containsExactly(payment(b));
    }

    @Test
    void duplicateLines() throws Exception {
        long a = pay(100);
        file(payment(a) + ",100", payment(a) + ",100", payment(a) + ",100");

        ReconciliationReport r = service.run(day);
        assertThat(r.matches()).containsExactly(new Match(payment(a), event(a), 2, 100));
        assertThat(r.exceptions()).containsExactly(
                new Mismatch(DUPLICATE_IN_FILE, payment(a), event(a), 3, 100L, 100L),
                new Mismatch(DUPLICATE_IN_FILE, payment(a), event(a), 4, 100L, 100L));
    }

    @Test
    void duplicatesWithDifferentAmountsMatchTheCorrectLine() throws Exception {
        long a = pay(100), b = pay(200);
        file(payment(a) + ",999", payment(a) + ",100",    // correct line second
                payment(b) + ",201", payment(b) + ",202", // no correct line
                "UNKNOWN-1,5", "UNKNOWN-1,5");

        ReconciliationReport r = service.run(day);
        assertThat(r.matches()).containsExactly(new Match(payment(a), event(a), 3, 100));
        assertThat(r.exceptions()).containsExactly(
                new Mismatch(DUPLICATE_IN_FILE, payment(a), event(a), 2, 100L, 999L),
                new Mismatch(AMOUNT_MISMATCH, payment(b), event(b), 4, 200L, 201L),
                new Mismatch(DUPLICATE_IN_FILE, payment(b), event(b), 5, 200L, 202L),
                new Mismatch(MISSING_IN_LEDGER, "UNKNOWN-1", null, 6, null, 5L),
                new Mismatch(DUPLICATE_IN_FILE, "UNKNOWN-1", null, 7, null, 5L));
    }

    // ---- what counts as a settlement ----

    @Test
    void holdsAndFailuresDoNotSettleButReversalsDo() throws Exception {
        start(10, true);
        long failed = start(20, true);
        transfers.fail(failed, "bank down");
        long completed = start(30, true);
        transfers.complete(completed);
        long reversed = start(40, false);
        transfers.reverse(reversed, "refund");
        moveToDay(day.atTime(12, 0));

        file(payment(completed) + ",30", payment(reversed) + ",40", "T" + reversed + "-REVERSAL,40",
                payment(failed) + ",20");
        ReconciliationReport r = service.run(day);
        assertThat(r.matches()).hasSize(3);
        assertThat(r.exceptions()).containsExactly(
                new Mismatch(MISSING_IN_LEDGER, payment(failed), null, 5, null, 20L));
    }

    @Test
    void daysAreCutAtMidnightInIndia() {
        long first = start(1, false);
        moveToDay(day.atStartOfDay());
        long last = start(2, false);
        moveToDay(day.atTime(23, 59, 59, 999_999_000));
        long next = start(3, false);
        moveToDay(day.plusDays(1).atStartOfDay());

        assertThat(repository.settledOn(day)).extracting(LedgerItem::reference)
                .containsExactly(payment(first), payment(last));
        assertThat(repository.settledOn(day.plusDays(1))).extracting(LedgerItem::reference)
                .containsExactly(payment(next));
    }

    // ---- rerunning the same day ----

    @Test
    void rerunningTheSameFileChangesNothing() throws Exception {
        long a = pay(100), b = pay(200);
        file(payment(a) + ",100", payment(a) + ",100", payment(b) + ",1", "UNKNOWN-1,5");

        ReconciliationReport first = service.run(day);
        ReconciliationReport second = service.run(day);
        assertThat(second.matches()).isEqualTo(first.matches()).hasSize(1);
        assertThat(second.exceptions()).isEqualTo(first.exceptions()).hasSize(3);
        assertThat(second.fileSha256()).isEqualTo(first.fileSha256());
        assertThat(first.runCount()).isEqualTo(1);
        assertThat(second.runCount()).isEqualTo(2);
    }

    @Test
    void rerunWithACorrectedFileClearsItsExceptionsAndNoOtherDays() throws Exception {
        LocalDate otherDay = day.plusDays(1);
        Files.writeString(dir.resolve(SettlementFile.fileName(otherDay)),
                "reference,settlement_date,amount_paise\nUNKNOWN-2," + otherDay + ",9\nTRAILER,1,9\n");
        ReconciliationReport other = service.run(otherDay);

        long a = pay(100);
        file(payment(a) + ",999");
        assertThat(service.run(day).exceptions()).hasSize(1);
        file(payment(a) + ",100");
        ReconciliationReport corrected = service.run(day);

        assertThat(corrected.exceptions()).isEmpty();
        assertThat(corrected.matches()).hasSize(1);
        assertThat(service.report(otherDay)).isEqualTo(other);
    }

    @Test
    void rerunPicksUpALateLedgerEntry() throws Exception {
        long a = pay(100);
        file(payment(a) + ",100");
        assertThat(service.run(day).exceptions()).isEmpty();

        long late = pay(50);
        assertThat(service.run(day).exceptions()).extracting(Mismatch::reference).containsExactly(payment(late));
    }

    @Test
    void failedRerunKeepsThePreviousResult() throws Exception {
        long a = pay(100);
        file(payment(a) + ",100");
        ReconciliationReport good = service.run(day);

        Files.writeString(path(), "reference,settlement_date,amount_paise\n" + payment(a) + "," + day + ",100\n");
        assertThatThrownBy(() -> service.run(day)).isInstanceOf(BadSettlementFileException.class);
        assertThat(service.report(day)).isEqualTo(good);

        Files.delete(path());
        assertThatThrownBy(() -> service.run(day)).isInstanceOf(NotFoundException.class);
        assertThat(service.report(day)).isEqualTo(good);

        // Through the real job: writing fails after the old rows were deleted.
        file(payment(a) + ",999", "UNKNOWN-\0,5"); // Postgres text cannot hold a NUL character
        assertThatThrownBy(() -> service.run(day)).isInstanceOf(RuntimeException.class)
                .isNotInstanceOf(BadSettlementFileException.class);
        assertThat(service.report(day)).isEqualTo(good);
    }

    @Test
    void concurrentRunsOfTheSameDayLeaveOneResult() throws Exception {
        long a = pay(100);
        pay(200);
        file(payment(a) + ",100", payment(a) + ",100");

        CountDownLatch go = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            List<Future<ReconciliationReport>> futures = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                futures.add(pool.submit(() -> {
                    go.await();
                    return service.run(day);
                }));
            }
            go.countDown();
            for (Future<ReconciliationReport> f : futures) {
                f.get();
            }
        }
        ReconciliationReport r = service.report(day);
        assertThat(r.runCount()).isEqualTo(8);
        assertThat(r.matches()).hasSize(1);
        assertThat(r.exceptions()).extracting(Mismatch::type).containsExactly(DUPLICATE_IN_FILE, MISSING_IN_FILE);
    }

    @Test
    void reconciliationNeverTouchesTheLedger() throws Exception {
        long a = pay(100);
        file(payment(a) + ",999", "UNKNOWN-1,5");
        long entries = count("ledger_entries"), events = count("transfer_events");
        service.run(day);
        service.run(day);
        assertThat(count("ledger_entries")).isEqualTo(entries);
        assertThat(count("transfer_events")).isEqualTo(events);
    }

    // ---- generator, bad files, HTTP ----

    @Test
    void generatedFileProducesExactlyTheInjectedErrors() throws Exception {
        for (int i = 1; i <= 12; i++) {
            pay(i * 10);
        }
        var errors = new SettlementFileGenerator.Errors(2, 1, 3, 2);
        var generated = generator.generate(day, errors, 42);
        String csv = Files.readString(path());

        ReconciliationReport r = service.run(day);
        assertThat(references(r, MISSING_IN_FILE)).hasSize(2).hasSameElementsAs(generated.missingInFile());
        assertThat(references(r, MISSING_IN_LEDGER)).hasSize(1).hasSameElementsAs(generated.missingInLedger());
        assertThat(references(r, AMOUNT_MISMATCH)).hasSize(3).hasSameElementsAs(generated.wrongAmounts());
        assertThat(references(r, DUPLICATE_IN_FILE)).hasSize(2).hasSameElementsAs(generated.duplicates());
        assertThat(r.matches()).hasSize(12 - 2 - 3);

        generator.generate(day, errors, 42);
        assertThat(Files.readString(path())).isEqualTo(csv); // same seed, same file

        generator.generate(day, SettlementFileGenerator.Errors.NONE, 42);
        assertThat(service.run(day).exceptions()).isEmpty();
    }

    @Test
    void generatorRefusesMoreErrorsThanSettlements() {
        pay(100);
        assertThatThrownBy(() -> generator.generate(day, new SettlementFileGenerator.Errors(1, 0, 1, 0), 1))
                .isInstanceOf(BadSettlementFileException.class);
        assertThat(path()).doesNotExist();
    }

    @Test
    void badFilesAreRejectedWhole() {
        String header = "reference,settlement_date,amount_paise\n";
        for (String bad : List.of(
                "",
                header,
                "wrong,header,here\nTRAILER,0,0\n",
                header + "A," + day + ",5\n",                             // truncated: no trailer
                header + "A," + day + ",5\nTRAILER,2,5\n",                // wrong count
                header + "A," + day + ",5\nTRAILER,1,6\n",                // wrong total
                header + "A," + day + ",5.00\nTRAILER,1,5\n",             // not integer paise
                header + "A," + day + ",-5\nTRAILER,1,-5\n",
                header + "," + day + ",5\nTRAILER,1,5\n",
                header + "A," + day + ",5,extra\nTRAILER,1,5\n",
                header + "A," + day.plusDays(1) + ",5\nTRAILER,1,5\n")) { // another day's file
            assertThatThrownBy(() -> SettlementFile.parse(day, bad)).as(bad)
                    .isInstanceOf(BadSettlementFileException.class);
        }
        assertThat(SettlementFile.parse(day, header + "TRAILER,0,0\n")).isEmpty(); // a quiet day is valid
    }

    @Test
    void futureDaysAreRefused() {
        assertThatThrownBy(() -> service.run(BusinessDay.today().plusDays(2)))
                .isInstanceOf(BadSettlementFileException.class).hasMessageContaining("future");
    }

    @Test
    void httpApi() throws Exception {
        long a = pay(100);
        pay(200);
        String url = "/reconciliations/" + day;
        var admin = ApiAuth.admin(mvc);
        mvc.perform(get(url).with(admin)).andExpect(status().isNotFound());
        mvc.perform(post(url).with(admin)).andExpect(status().isNotFound()); // no file yet
        mvc.perform(post(url + "/simulated-file").param("wrongAmounts", "1").with(admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.wrongAmounts.length()").value(1));
        mvc.perform(post(url).with(admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.matches.length()").value(1))
                .andExpect(jsonPath("$.exceptions[0].type").value("AMOUNT_MISMATCH"));
        mvc.perform(get(url).with(admin)).andExpect(status().isOk()).andExpect(jsonPath("$.runCount").value(1));
        file(payment(a) + ",not-a-number");
        mvc.perform(post(url).with(admin)).andExpect(status().isUnprocessableContent());
        mvc.perform(get("/reconciliations/not-a-date").with(admin)).andExpect(status().isBadRequest());
    }

    // ---- helpers ----

    private long pay(long paise) {
        long id = start(paise, false);
        moveToDay(day.atTime(12, 0));
        return id;
    }

    private long start(long paise, boolean hold) {
        return transfers.transfer(UUID.randomUUID().toString(),
                new TransferCommand(alice.id(), bob.id(), paise, "pay", hold)).transfer().id();
    }

    /**
     * Moves events created just now to a past IST time. The audit trail is append-only, so this has to
     * switch triggers off, which only this test's superuser connection may do.
     */
    private void moveToDay(LocalDateTime istTime) {
        OffsetDateTime when = istTime.atZone(ZoneId.of("Asia/Kolkata")).toOffsetDateTime();
        tx.executeWithoutResult(s -> {
            jdbc.sql("SET LOCAL session_replication_role = replica").update();
            jdbc.sql("""
                            UPDATE transfer_events SET created_at = :when
                             WHERE created_at > now() - interval '1 day'
                               AND transfer_id IN (SELECT id FROM transfers WHERE from_account_id = :alice)
                            """).param("when", when).param("alice", alice.id()).update();
        });
    }

    private static String payment(long transferId) {
        return "T" + transferId + "-PAYMENT";
    }

    private long event(long transferId) {
        return jdbc.sql("SELECT id FROM transfer_events WHERE transfer_id = ? AND to_status = 'COMPLETED'")
                .param(transferId).query(Long.class).single();
    }

    /** Writes the day's file by hand from "reference,amount" pairs, with a correct trailer. */
    private void file(String... pairs) throws Exception {
        StringBuilder csv = new StringBuilder("reference,settlement_date,amount_paise\n");
        long total = 0;
        for (String pair : pairs) {
            String[] f = pair.split(",");
            csv.append(f[0]).append(',').append(day).append(',').append(f[1]).append('\n');
            total += f[1].matches("\\d+") ? Long.parseLong(f[1]) : 0;
        }
        Files.writeString(path(), csv.append("TRAILER,").append(pairs.length).append(',').append(total).append('\n'));
    }

    private Path path() {
        return dir.resolve(SettlementFile.fileName(day));
    }

    private static List<String> references(ReconciliationReport r, ExceptionType type) {
        return r.exceptions().stream().filter(e -> e.type() == type).map(Mismatch::reference).toList();
    }

    private long count(String table) {
        return jdbc.sql("SELECT COUNT(*) FROM " + table).query(Long.class).single();
    }
}
