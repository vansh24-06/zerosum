package com.zerosum.ledger.risk;

import com.zerosum.ledger.TestcontainersConfiguration;
import com.zerosum.ledger.account.AccountRepository;
import com.zerosum.ledger.account.AccountService;
import com.zerosum.ledger.common.AccountType;
import com.zerosum.ledger.journal.JournalService;
import com.zerosum.ledger.transfer.TransferCommand;
import com.zerosum.ledger.transfer.TransferService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.zerosum.ledger.journal.PostingLine.credit;
import static com.zerosum.ledger.journal.PostingLine.debit;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 7 item 5: parallel transfers can't both slip under the daily limit (₹100.00 here).
 *
 * <p>The danger is check-then-act: two transfers each read "₹0 spent today", each decide ₹60 fits, and both
 * write: ₹120 out. It can't happen here because the check runs AFTER the payer's row lock (the same
 * id-ordered lock every transfer takes): the second transfer waits, and under READ COMMITTED its next
 * statement sees the first one's committed debit. The first test pins that exact interleaving down; the
 * others race real threads, many rounds, to show nothing slips through in practice either.
 *
 * <p>A bigger connection pool than the default 10, so the threads really contend in Postgres.
 */
@SpringBootTest(properties = {"spring.datasource.hikari.maximum-pool-size=24", "ledger.outbox.enabled=false",
        "ledger.transfers.hold-expiry.enabled=false", "ledger.risk.daily-outgoing-paise=10000"})
@Import(TestcontainersConfiguration.class)
@Timeout(300)
class RiskConcurrencyTest {

    static final long LIMIT = 10_000;

    @Autowired TransferService transfers;
    @Autowired KillSwitchService switches;
    @Autowired AccountService accounts;
    @Autowired AccountRepository accountRows;
    @Autowired JournalService journal;
    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate tx;

    long cash;

    @BeforeEach
    void setUp() {
        cash = accounts.open("cash:" + UUID.randomUUID(), "Cash", AccountType.ASSET).id();
    }

    /**
     * Deterministic: a transaction holds the payer's lock and debits ₹60 (standing in for a transfer in
     * progress). A ₹60 transfer arrives and blocks on that lock. Only once it is provably waiting does the
     * debit commit. The transfer must then see it, and refuse.
     */
    @Test
    void aTransferWaitingForTheLockSeesTheDebitThatCommittedMeanwhile() throws Exception {
        long payer = wallet(100_000);
        long payee = wallet(0);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> waiting = tx.execute(status -> {
                accountRows.lockInIdOrder(List.of(payer));
                journal.post("in progress", List.of(debit(payer, 6_000), credit(cash, 6_000)));
                Future<?> f = pool.submit(() -> transfers.transfer(UUID.randomUUID().toString(),
                        new TransferCommand(payer, payee, 6_000, "second")));
                awaitBlockedOnALock();
                return f; // returning commits: the lock is released, the debit is visible
            });

            assertThat(rootCause(waiting)).isInstanceOf(RiskRefusedException.class)
                    .extracting(e -> ((RiskRefusedException) e).rule()).isEqualTo(RiskRule.DAILY_LIMIT);
            assertThat(debitsToday(payer)).isEqualTo(6_000);
        } finally {
            pool.shutdownNow();
        }
    }

    /** The case as stated: two parallel transfers that each fit, but not together. Exactly one wins, every time. */
    @Test
    void twoParallelTransfersCannotBothSlipUnderTheLimit() throws Exception {
        for (int round = 0; round < 50; round++) {
            long payer = wallet(100_000);
            List<Callable<Boolean>> both = List.of(attempt(payer, wallet(0), 6_000), attempt(payer, wallet(0), 6_000));

            assertThat(runTogether(both)).as("round " + round).containsExactlyInAnyOrder(true, false);
            assertThat(debitsToday(payer)).isEqualTo(6_000);
        }
    }

    /** Many at once: 8 threads x ₹30 against ₹100, 20 rounds. Exactly 3 fit each time; total out never passes. */
    @Test
    void manyParallelTransfersNeverPassTheLimit() throws Exception {
        int threads = 8;
        for (int round = 0; round < 20; round++) {
            long payer = wallet(100_000);
            List<Callable<Boolean>> tasks = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                tasks.add(attempt(payer, wallet(0), 3_000));
            }

            List<Boolean> results = runTogether(tasks);

            assertThat(results.stream().filter(ok -> ok).count()).as("round " + round).isEqualTo(3);
            assertThat(debitsToday(payer)).isEqualTo(9_000).isLessThanOrEqualTo(LIMIT);
            assertThat(accounts.balanceOf(payer).balancePaise()).isEqualTo(100_000 - 9_000);
            // Each refusal was recorded, after its own rollback.
            assertThat(jdbc.sql("SELECT COUNT(*) FROM risk_decisions WHERE from_account_id = ? AND rule = 'DAILY_LIMIT'")
                    .param(payer).query(Long.class).single()).isEqualTo(threads - 3);
        }
    }

    /** A freeze takes the wallet lock too: it waits for a transfer in progress, and the next transfer is refused. */
    @Test
    void aFreezeWaitsForATransferInProgressAndAppliesFromThen() throws Exception {
        long payer = wallet(100_000);
        long payee = wallet(0);
        long admin = jdbc.sql("SELECT id FROM users WHERE username = 'admin'").query(Long.class).single();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> freeze = tx.execute(status -> {
                accountRows.lockInIdOrder(List.of(payer)); // a transfer in progress holds the payer's lock
                Future<?> f = pool.submit(() -> switches.setFrozen(admin, payer, true, "test"));
                awaitBlockedOnALock();
                assertThat(f).isNotDone();
                return f;
            });
            freeze.get(30, TimeUnit.SECONDS);

            assertThat(attempt(payer, payee, 100).call()).isFalse();
            assertThat(jdbc.sql("SELECT rule FROM risk_decisions WHERE from_account_id = ?").param(payer)
                    .query(String.class).single()).isEqualTo("WALLET_FROZEN");
        } finally {
            pool.shutdownNow();
        }
    }

    // ---- helpers ----

    private long wallet(long paise) {
        long id = accounts.open("w:" + UUID.randomUUID(), "wallet", AccountType.LIABILITY).id();
        if (paise > 0) {
            journal.post("top-up", List.of(debit(cash, paise), credit(id, paise)));
        }
        return id;
    }

    /** True if the transfer went through, false if a risk rule refused it; anything else fails the test. */
    private Callable<Boolean> attempt(long from, long to, long paise) {
        return () -> {
            try {
                transfers.transfer(UUID.randomUUID().toString(), new TransferCommand(from, to, paise, "race"));
                return true;
            } catch (RiskRefusedException e) {
                return false;
            }
        };
    }

    private long debitsToday(long account) {
        return jdbc.sql("SELECT COALESCE(SUM(amount_paise), 0) FROM ledger_entries WHERE account_id = ? AND direction = 'DEBIT'")
                .param(account).query(Long.class).single();
    }

    /**
     * Waits until some Postgres session is waiting for a lock. pg_locks is read live (pg_stat_activity would
     * be a snapshot frozen at the first read in this transaction).
     */
    private void awaitBlockedOnALock() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (jdbc.sql("SELECT COUNT(*) FROM pg_locks WHERE NOT granted").query(Long.class).single() == 0) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("nothing ever waited for the lock");
            }
            Thread.onSpinWait();
        }
    }

    private static Throwable rootCause(Future<?> f) throws InterruptedException {
        try {
            f.get(30, TimeUnit.SECONDS);
            throw new AssertionError("expected the transfer to be refused");
        } catch (ExecutionException e) {
            return e.getCause();
        } catch (java.util.concurrent.TimeoutException e) {
            throw new AssertionError("the transfer never finished", e);
        }
    }

    /** Starts every task at the same instant and returns their results in order. */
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
                results.add(f.get(60, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
