package com.zerosum.ledger.transfer;

import com.zerosum.ledger.MutableClock;
import com.zerosum.ledger.TestcontainersConfiguration;
import com.zerosum.ledger.account.Account;
import com.zerosum.ledger.account.AccountRepository;
import com.zerosum.ledger.account.AccountService;
import com.zerosum.ledger.common.AccountType;
import com.zerosum.ledger.common.IllegalTransitionException;
import com.zerosum.ledger.journal.JournalService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.zerosum.ledger.journal.PostingLine.credit;
import static com.zerosum.ledger.journal.PostingLine.debit;
import static com.zerosum.ledger.transfer.TransferStatus.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Hardening proof for hold expiry, driven by a clock the test moves by hand. An expired hold is
 * released by NEW ledger entries and a NEW event; nothing is updated or deleted; settled transfers are
 * never touched; and racing jobs release each hold exactly once. The background job is off here.
 */
@SpringBootTest(properties = {"ledger.transfers.hold-expiry.enabled=false", "ledger.outbox.enabled=false",
        "ledger.transfers.hold-ttl=10m"})
@Import({TestcontainersConfiguration.class, MutableClock.Config.class})
@Timeout(120)
class HoldExpiryTest {

    static final Duration TTL = Duration.ofMinutes(10);

    @Autowired TransferService transfers;
    @Autowired HoldExpiry holdExpiry;
    @Autowired MutableClock clock;
    @Autowired AccountService accounts;
    @Autowired AccountRepository accountRows;
    @Autowired JournalService journal;
    @Autowired JdbcClient jdbc;

    Account alice, bob, inFlight;
    long inFlightBefore;

    @BeforeEach
    void setUp() {
        // Clear holds left over by other tests in this class, so counts below are exact.
        clock.advance(Duration.ofDays(1));
        holdExpiry.releaseExpired();

        String run = UUID.randomUUID().toString();
        Account cash = accounts.open("cash:" + run, "Cash", AccountType.ASSET);
        alice = accounts.open("alice:" + run, "Alice", AccountType.LIABILITY);
        bob = accounts.open("bob:" + run, "Bob", AccountType.LIABILITY);
        inFlight = accountRows.findByCode(TransferService.IN_FLIGHT_CODE).orElseThrow();
        inFlightBefore = balance(inFlight);
        journal.post("top-up", List.of(debit(cash.id(), 10_000), credit(alice.id(), 10_000)));
    }

    @Test
    void holdIsReleasedOnlyOnceItsTtlHasPassed() {
        Transfer hold = hold(400);
        assertThat(hold.holdExpiresAt().toInstant())
                .isEqualTo(clock.instant().plus(TTL).truncatedTo(ChronoUnit.MICROS));
        long entriesBefore = count("ledger_entries");

        clock.advance(TTL.minusSeconds(1));
        assertThat(holdExpiry.releaseExpired()).isZero();
        assertThat(transfers.get(hold.id()).status()).isEqualTo(PENDING);
        assertBalances(9_600, 0, 400);

        clock.advance(Duration.ofSeconds(1)); // exactly at the deadline
        assertThat(holdExpiry.releaseExpired()).isEqualTo(1);

        assertThat(transfers.get(hold.id()).status()).isEqualTo(FAILED);
        assertBalances(10_000, 0, 0);
        List<TransferEvent> events = transfers.events(hold.id());
        assertThat(events).extracting(TransferEvent::toStatus).containsExactly(PENDING, FAILED);
        assertThat(events.get(1).reason()).isEqualTo(TransferService.HOLD_EXPIRED);

        // Written as ledger entries: the hold's own entries are still there, plus a refund.
        assertThat(count("ledger_entries")).isEqualTo(entriesBefore + 2);
        assertThat(entries(hold.ledgerTransactionId())).containsExactlyInAnyOrder(
                "DEBIT " + alice.id() + " 400", "CREDIT " + inFlight.id() + " 400");
        assertThat(entries(events.get(1).ledgerTransactionId())).containsExactlyInAnyOrder(
                "DEBIT " + inFlight.id() + " 400", "CREDIT " + alice.id() + " 400");
        // ...and published like any other change.
        assertThat(jdbc.sql("SELECT event_type FROM outbox WHERE transfer_event_id = ?")
                .param(events.get(1).id()).query(String.class).single()).isEqualTo("transfer.failed");

        assertThat(holdExpiry.releaseExpired()).isZero(); // rerunning changes nothing
        assertThat(count("ledger_entries")).isEqualTo(entriesBefore + 2);
    }

    @Test
    void anExpiredHoldCannotBeCompletedEvenBeforeTheJobRuns() {
        Transfer hold = hold(400);
        clock.advance(TTL);

        assertThatThrownBy(() -> transfers.complete(hold.id()))
                .isInstanceOf(IllegalTransitionException.class).hasMessageContaining("hold expired");
        assertBalances(9_600, 0, 400);

        assertThat(holdExpiry.releaseExpired()).isEqualTo(1);
        assertThatThrownBy(() -> transfers.complete(hold.id())).isInstanceOf(IllegalTransitionException.class);
        assertBalances(10_000, 0, 0);
    }

    @Test
    void settledTransfersAreNeverTouched() {
        Transfer completed = hold(100);
        transfers.complete(completed.id());
        Transfer failed = hold(200);
        transfers.fail(failed.id(), "payer cancelled");
        Transfer oneStep = transfers.transfer(UUID.randomUUID().toString(),
                new TransferCommand(alice.id(), bob.id(), 300, "pay")).transfer();
        assertThat(oneStep.holdExpiresAt()).isNull();

        clock.advance(TTL.multipliedBy(100));
        assertThat(holdExpiry.releaseExpired()).isZero();

        assertThat(transfers.get(completed.id()).status()).isEqualTo(COMPLETED);
        assertThat(transfers.get(failed.id()).status()).isEqualTo(FAILED);
        assertThat(transfers.events(failed.id())).hasSize(2);
        assertThat(transfers.get(oneStep.id()).status()).isEqualTo(COMPLETED);
        assertBalances(9_600, 400, 0);
    }

    @Test
    void concurrentJobsReleaseEachHoldExactlyOnce() throws Exception {
        List<Transfer> holds = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            holds.add(hold(100));
        }
        clock.advance(TTL);

        // Four "app instances" run the job at the same instant.
        List<Callable<Integer>> jobs = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            jobs.add(holdExpiry::releaseExpired);
        }
        assertThat(runTogether(jobs).stream().mapToInt(Integer::intValue).sum()).isEqualTo(30);

        for (Transfer t : holds) {
            assertThat(transfers.events(t.id())).extracting(TransferEvent::toStatus).containsExactly(PENDING, FAILED);
        }
        assertBalances(10_000, 0, 0);
    }

    // ---- helpers ----

    private Transfer hold(long paise) {
        return transfers.transfer(UUID.randomUUID().toString(),
                new TransferCommand(alice.id(), bob.id(), paise, "pay", true)).transfer();
    }

    private void assertBalances(long a, long b, long held) {
        assertThat(balance(alice)).isEqualTo(a);
        assertThat(balance(bob)).isEqualTo(b);
        assertThat(balance(inFlight) - inFlightBefore).isEqualTo(held);
    }

    private long balance(Account a) {
        return accounts.balanceOf(a.id()).balancePaise();
    }

    private long count(String table) {
        return jdbc.sql("SELECT COUNT(*) FROM " + table).query(Long.class).single();
    }

    private List<String> entries(long ledgerTransactionId) {
        return jdbc.sql("SELECT direction || ' ' || account_id || ' ' || amount_paise FROM ledger_entries "
                        + "WHERE transaction_id = ?")
                .param(ledgerTransactionId).query(String.class).list();
    }

    private static <T> List<T> runTogether(List<Callable<T>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> task : tasks) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return task.call();
                }));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> f : futures) {
                results.add(f.get());
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
