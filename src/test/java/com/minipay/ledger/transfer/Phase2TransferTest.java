package com.minipay.ledger.transfer;

import com.minipay.ledger.TestcontainersConfiguration;
import com.minipay.ledger.account.Account;
import com.minipay.ledger.account.AccountService;
import com.minipay.ledger.common.AccountType;
import com.minipay.ledger.common.IdempotencyConflictException;
import com.minipay.ledger.common.InsufficientFundsException;
import com.minipay.ledger.common.InvalidPostingException;
import com.minipay.ledger.journal.JournalService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.minipay.ledger.journal.PostingLine.credit;
import static com.minipay.ledger.journal.PostingLine.debit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Phase 2 proof: overdraft check, idempotency and locking hold under real concurrency on real Postgres. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@Timeout(120)
class Phase2TransferTest {

    @Autowired TransferService transfers;
    @Autowired AccountService accounts;
    @Autowired JournalService journal;
    @Autowired JdbcClient jdbc;

    Account cash, alice, bob;

    @BeforeEach
    void fundAlice() {
        String run = UUID.randomUUID().toString().substring(0, 8);
        cash = accounts.open("bank:cash:" + run, "Cash", AccountType.ASSET);
        alice = accounts.open("wallet:alice:" + run, "Alice", AccountType.LIABILITY);
        bob = accounts.open("wallet:bob:" + run, "Bob", AccountType.LIABILITY);
        topUp(alice, 100_00);
    }

    @Test
    void movesMoneyAndCanSpendTheExactBalance() {
        TransferService.Result result = transfers.transfer(key(), pay(alice, bob, 100_00));

        assertThat(result.replayed()).isFalse();
        assertThat(balance(alice)).isZero();
        assertThat(balance(bob)).isEqualTo(100_00);
        assertThat(transfers.get(result.transfer().id())).isEqualTo(result.transfer());
    }

    @Test
    void overdraftIsRejectedAndReleasesTheKey() {
        String key = key();
        assertThatThrownBy(() -> transfers.transfer(key, pay(alice, bob, 100_01)))
                .isInstanceOf(InsufficientFundsException.class);
        assertThat(balance(alice)).isEqualTo(100_00);
        assertThat(balance(bob)).isZero();

        // Nothing was saved under the key, so the same request can succeed after a top-up.
        topUp(alice, 1);
        assertThat(transfers.transfer(key, pay(alice, bob, 100_01)).replayed()).isFalse();
        assertThat(balance(alice)).isZero();
    }

    @Test
    void retryReturnsTheOriginalAndMovesMoneyOnce() {
        String key = key();
        Transfer first = transfers.transfer(key, pay(alice, bob, 60_00)).transfer();
        // Alice now has 40.00, so re-running the overdraft check would wrongly fail this retry.
        TransferService.Result retry = transfers.transfer(key, pay(alice, bob, 60_00));

        assertThat(retry.replayed()).isTrue();
        assertThat(retry.transfer()).isEqualTo(first);
        assertThat(balance(bob)).isEqualTo(60_00);
    }

    @Test
    void sameKeyWithDifferentRequestIsRejected() {
        String key = key();
        transfers.transfer(key, pay(alice, bob, 10_00));
        assertThatThrownBy(() -> transfers.transfer(key, pay(alice, bob, 20_00)))
                .isInstanceOf(IdempotencyConflictException.class);
        assertThat(balance(bob)).isEqualTo(10_00);
    }

    @Test
    void invalidTransfersAreRejected() {
        assertThatThrownBy(() -> transfers.transfer(key(), pay(alice, alice, 1)))
                .isInstanceOf(InvalidPostingException.class);
        assertThatThrownBy(() -> transfers.transfer(key(), pay(alice, cash, 1)))
                .isInstanceOf(InvalidPostingException.class);
        assertThatThrownBy(() -> transfers.transfer(key(), new TransferCommand(alice.id(), 999_999_999L, 1, "x")))
                .isInstanceOf(InvalidPostingException.class);
        assertThatThrownBy(() -> transfers.transfer(key(), pay(alice, bob, -1)))
                .isInstanceOf(InvalidPostingException.class);
    }

    @Test
    void concurrentSpendsNeverOverdraw() throws Exception {
        // 40 threads each try to spend 10.00 from a balance of 100.00: exactly 10 can win.
        List<Callable<Boolean>> tasks = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            tasks.add(() -> {
                try {
                    transfers.transfer(key(), pay(alice, bob, 10_00));
                    return true;
                } catch (InsufficientFundsException e) {
                    return false;
                }
            });
        }
        assertThat(runTogether(tasks).stream().filter(ok -> ok).count()).isEqualTo(10);
        assertThat(balance(alice)).isZero();
        assertThat(balance(bob)).isEqualTo(100_00);
    }

    @Test
    void concurrentRetriesOfOneKeyMoveMoneyOnce() throws Exception {
        String key = key();
        List<Callable<TransferService.Result>> tasks = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            tasks.add(() -> transfers.transfer(key, pay(alice, bob, 10_00)));
        }
        List<TransferService.Result> results = runTogether(tasks);

        assertThat(results).filteredOn(r -> !r.replayed()).hasSize(1);
        assertThat(results).extracting(r -> r.transfer().id()).containsOnly(results.getFirst().transfer().id());
        assertThat(balance(bob)).isEqualTo(10_00);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM transfers WHERE idempotency_key = ?").param(key)
                .query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void oppositeTransfersDoNotDeadlock() throws Exception {
        topUp(bob, 100_00);
        List<Callable<Boolean>> tasks = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            TransferCommand cmd = i % 2 == 0 ? pay(alice, bob, 1_00) : pay(bob, alice, 1_00);
            tasks.add(() -> {
                transfers.transfer(key(), cmd); // a Postgres deadlock would surface as an exception
                return true;
            });
        }
        assertThat(runTogether(tasks)).hasSize(100);
        assertThat(balance(alice)).isEqualTo(100_00);
        assertThat(balance(bob)).isEqualTo(100_00);
    }

    /** Releases every task at the same instant; any unexpected exception fails the test. */
    private <T> List<T> runTogether(List<Callable<T>> tasks) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(tasks.size())) {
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
                try {
                    results.add(f.get());
                } catch (ExecutionException e) {
                    throw new AssertionError("concurrent task failed", e.getCause());
                }
            }
            return results;
        }
    }

    private void topUp(Account wallet, long paise) {
        journal.post("top-up", List.of(debit(cash.id(), paise), credit(wallet.id(), paise)));
    }

    private static TransferCommand pay(Account from, Account to, long paise) {
        return new TransferCommand(from.id(), to.id(), paise, "payment");
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private long balance(Account a) {
        return accounts.balanceOf(a.id()).balancePaise();
    }
}
