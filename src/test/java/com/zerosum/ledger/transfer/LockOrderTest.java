package com.zerosum.ledger.transfer;

import com.zerosum.ledger.TestcontainersConfiguration;
import com.zerosum.ledger.account.Account;
import com.zerosum.ledger.account.AccountRepository;
import com.zerosum.ledger.account.AccountService;
import com.zerosum.ledger.common.AccountType;
import com.zerosum.ledger.common.InsufficientFundsException;
import com.zerosum.ledger.journal.JournalService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.zerosum.ledger.journal.PostingLine.credit;
import static com.zerosum.ledger.journal.PostingLine.debit;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Hardening proof for lock ordering. Every path that locks accounts locks them in id order, so two
 * transactions can never each hold the lock the other wants: no deadlock, however the transfers are
 * aimed. Postgres detects real deadlocks (after deadlock_timeout, 1s) and aborts one side with SQLSTATE
 * 40P01, which reaches the caller as an exception. So "no unexpected exception" means "no deadlock",
 * and the control test shows this setup does catch one when locks are taken in the wrong order.
 *
 * <p>A bigger connection pool than the default 10, so more transactions really contend in Postgres
 * at once instead of queueing for a connection in Java.
 */
@SpringBootTest(properties = {"spring.datasource.hikari.maximum-pool-size=24", "ledger.outbox.enabled=false",
        "ledger.transfers.hold-expiry.enabled=false"})
@Import(TestcontainersConfiguration.class)
@Timeout(300)
class LockOrderTest {

    static final long START = 1_000_000;   // ₹10,000.00 per wallet
    static final int THREADS = 32;

    @Autowired TransferService transfers;
    @Autowired AccountService accounts;
    @Autowired AccountRepository accountRows;
    @Autowired JournalService journal;
    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate tx;

    Account cash;
    String run;

    @BeforeEach
    void setUp() {
        run = UUID.randomUUID().toString().substring(0, 8);
        cash = accounts.open("cash:" + run, "Cash", AccountType.ASSET);
    }

    /** The control: locking in caller order (A then B vs B then A) DOES deadlock, and we see it. */
    @Test
    void lockingInCallerOrderDeadlocksAndIsDetected() throws Exception {
        long a = wallet("a").id();
        long b = wallet("b").id();
        CyclicBarrier bothHoldOneLock = new CyclicBarrier(2);

        List<Callable<String>> sides = List.of(() -> lockBoth(a, b, bothHoldOneLock),
                () -> lockBoth(b, a, bothHoldOneLock));
        List<String> outcomes = runTogether(sides);

        assertThat(outcomes).containsExactlyInAnyOrder("ok", "40P01");
    }

    /** The real thing: many threads sending money A→B and B→A at once. */
    @Test
    void oppositeTransfersFromManyThreadsNeverDeadlock() throws Exception {
        Account a = wallet("a");
        Account b = wallet("b");
        int perThread = 60;
        List<Callable<Integer>> tasks = new ArrayList<>();
        for (int t = 0; t < THREADS; t++) {
            boolean aToB = t % 2 == 0;
            tasks.add(() -> {
                for (int i = 0; i < perThread; i++) {
                    transfers.transfer(UUID.randomUUID().toString(), aToB
                            ? new TransferCommand(a.id(), b.id(), 7, "a->b")
                            : new TransferCommand(b.id(), a.id(), 7, "b->a"));
                }
                return perThread;
            });
        }

        // Any exception (a deadlock, a lock timeout) would fail runTogether.
        assertThat(runTogether(tasks).stream().mapToInt(Integer::intValue).sum()).isEqualTo(THREADS * perThread);
        // Equal traffic both ways: everyone ends where they started, and nothing was created or lost.
        assertThat(balance(a)).isEqualTo(START);
        assertThat(balance(b)).isEqualTo(START);
        assertThat(transferCount(a, b) + transferCount(b, a)).isEqualTo(THREADS * perThread);
        assertLedgerBalanced();
    }

    /**
     * Every kind of operation at once around a ring A→B→C→A and back: one-step transfers, holds that are
     * completed or failed, reversals (which lock both accounts again, from the payee's side).
     */
    @Test
    void mixedLifecycleAroundARingNeverDeadlocksAndBalancesAgree() throws Exception {
        List<Account> ring = List.of(wallet("a"), wallet("b"), wallet("c"));
        Account inFlight = accountRows.findByCode(TransferService.IN_FLIGHT_CODE).orElseThrow();
        long inFlightBefore = balance(inFlight);
        AtomicInteger refused = new AtomicInteger();
        List<Long> created = Collections.synchronizedList(new ArrayList<>());

        List<Callable<Integer>> tasks = new ArrayList<>();
        for (int t = 0; t < THREADS; t++) {
            Random random = new Random(t); // reproducible per thread
            tasks.add(() -> {
                List<Transfer> mineCompleted = new ArrayList<>();
                for (int i = 0; i < 40; i++) {
                    Account from = ring.get(random.nextInt(3));
                    Account to = ring.get((ring.indexOf(from) + 1 + random.nextInt(2)) % 3);
                    long paise = 1 + random.nextInt(500);
                    try {
                        switch (random.nextInt(4)) {
                            case 0 -> mineCompleted.add(oneStep(from, to, paise, created));
                            case 1 -> {
                                Transfer h = hold(from, to, paise, created);
                                mineCompleted.add(transfers.complete(h.id()));
                            }
                            case 2 -> transfers.fail(hold(from, to, paise, created).id(), "cancelled");
                            default -> {
                                if (!mineCompleted.isEmpty()) {
                                    transfers.reverse(mineCompleted.remove(random.nextInt(mineCompleted.size()))
                                            .id(), "refund");
                                }
                            }
                        }
                    } catch (InsufficientFundsException e) {
                        refused.incrementAndGet(); // a business "no", not a locking problem
                    }
                }
                return 1;
            });
        }
        runTogether(tasks);

        // Every hold was settled, and money only moved between the three wallets.
        assertThat(balance(inFlight)).isEqualTo(inFlightBefore);
        assertThat(ring.stream().mapToLong(this::balance).sum()).isEqualTo(3 * START);

        // Each wallet's ledger balance is exactly what its transfers' final statuses say it should be.
        ConcurrentHashMap<Long, Long> expected = new ConcurrentHashMap<>();
        ring.forEach(acct -> expected.put(acct.id(), START));
        for (long id : created) {
            Transfer t = transfers.get(id);
            if (t.status() == TransferStatus.COMPLETED) {
                expected.merge(t.fromAccountId(), -t.amountPaise(), Long::sum);
                expected.merge(t.toAccountId(), t.amountPaise(), Long::sum);
            } else {
                assertThat(t.status()).isIn(TransferStatus.FAILED, TransferStatus.REVERSED); // never left PENDING
            }
        }
        for (Account acct : ring) {
            assertThat(balance(acct)).as(acct.code()).isEqualTo(expected.get(acct.id()));
        }
        assertThat(created).hasSizeGreaterThan(THREADS * 20);
        assertThat(refused.get()).isLessThan(created.size() / 10); // the test really exercised locking
        assertLedgerBalanced();
    }

    // ---- helpers ----

    private Account wallet(String name) {
        Account w = accounts.open(name + ":" + run, name, AccountType.LIABILITY);
        journal.post("fund", List.of(debit(cash.id(), START), credit(w.id(), START)));
        return w;
    }

    private Transfer oneStep(Account from, Account to, long paise, List<Long> created) {
        Transfer t = transfers.transfer(UUID.randomUUID().toString(),
                new TransferCommand(from.id(), to.id(), paise, "ring")).transfer();
        created.add(t.id());
        return t;
    }

    private Transfer hold(Account from, Account to, long paise, List<Long> created) {
        Transfer t = transfers.transfer(UUID.randomUUID().toString(),
                new TransferCommand(from.id(), to.id(), paise, "ring", true)).transfer();
        created.add(t.id());
        return t;
    }

    /** Locks {@code first} then {@code second}, in that order, in one transaction. Returns "ok" or the SQLSTATE. */
    private String lockBoth(long first, long second, CyclicBarrier barrier) {
        try {
            tx.executeWithoutResult(s -> {
                jdbc.sql("SELECT id FROM accounts WHERE id = ? FOR UPDATE").param(first).query(Long.class).single();
                await(barrier); // both now hold one lock and want the other's
                jdbc.sql("SELECT id FROM accounts WHERE id = ? FOR UPDATE").param(second).query(Long.class).single();
            });
            return "ok";
        } catch (RuntimeException e) {
            for (Throwable c = e; c != null; c = c.getCause()) {
                if (c instanceof SQLException sql) {
                    return sql.getSQLState();
                }
            }
            throw e;
        }
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private long balance(Account a) {
        return accounts.balanceOf(a.id()).balancePaise();
    }

    private long transferCount(Account from, Account to) {
        return jdbc.sql("SELECT COUNT(*) FROM transfers WHERE from_account_id = ? AND to_account_id = ?")
                .params(from.id(), to.id()).query(Long.class).single();
    }

    /** Across the WHOLE ledger, debits equal credits. */
    private void assertLedgerBalanced() {
        assertThat(jdbc.sql("""
                        SELECT COALESCE(SUM(CASE direction WHEN 'DEBIT' THEN amount_paise ELSE -amount_paise END), 0)
                          FROM ledger_entries
                        """).query(Long.class).single()).isZero();
    }

    /** Starts every task at the same instant; any exception in any task fails the test. */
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
                results.add(f.get(240, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
