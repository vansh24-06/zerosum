package com.zerosum.ledger.outbox;

import com.zerosum.ledger.TestcontainersConfiguration;
import com.zerosum.ledger.account.Account;
import com.zerosum.ledger.account.AccountService;
import com.zerosum.ledger.common.AccountType;
import com.zerosum.ledger.journal.JournalService;
import com.zerosum.ledger.transfer.Transfer;
import com.zerosum.ledger.transfer.TransferCommand;
import com.zerosum.ledger.transfer.TransferService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static com.zerosum.ledger.journal.PostingLine.credit;
import static com.zerosum.ledger.journal.PostingLine.debit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Phase 4 proof: no event without a committed change, no change without an event, and a crashing
 * publisher neither loses nor double-processes. The background publisher is off so tests drive it.
 */
@SpringBootTest(properties = "ledger.outbox.enabled=false")
@Import(TestcontainersConfiguration.class)
@Timeout(120)
class Phase4OutboxTest {

    @Autowired TransferService transfers;
    @Autowired AccountService accounts;
    @Autowired JournalService journal;
    @Autowired OutboxRepository outbox;
    @Autowired InAppEventPublisher inApp;
    @Autowired OutboxRelay relay;
    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired PlatformTransactionManager txManager;

    Account alice, bob;

    @BeforeEach
    void setUp() {
        relay.drain();
        String run = UUID.randomUUID().toString();
        Account cash = accounts.open("cash:" + run, "Cash", AccountType.ASSET);
        alice = accounts.open("alice:" + run, "Alice", AccountType.LIABILITY);
        bob = accounts.open("bob:" + run, "Bob", AccountType.LIABILITY);
        journal.post("top-up", List.of(debit(cash.id(), 1_000), credit(alice.id(), 1_000)));
    }

    @Test
    void everyStateChangeIsPublishedInOrder() {
        Transfer t = start(true);
        transfers.complete(t.id());
        transfers.complete(t.id()); // a no-op retry must not add an event
        transfers.reverse(t.id(), "refund");
        assertThat(unsent()).isEqualTo(3);

        relay.drain();
        assertThat(unsent()).isZero();
        assertThat(messages(t)).containsExactly(
                "Transfer of ₹4.00 is PENDING", "Transfer of ₹4.00 is COMPLETED", "Transfer of ₹4.00 is REVERSED");
    }

    @Test
    void rolledBackTransferLeavesNoEvent() {
        long before = count("outbox");
        tx.executeWithoutResult(status -> {
            start(false);
            assertThat(count("outbox")).isEqualTo(before + 1); // written...
            // ...but a publisher on another connection must not see it yet.
            assertThat(CompletableFuture.supplyAsync(relay::publishNext).join()).isFalse();
            status.setRollbackOnly();
        });

        assertThat(count("outbox")).isEqualTo(before);
        assertThat(relay.publishNext()).isFalse();
        assertThat(accounts.balanceOf(bob.id()).balancePaise()).isZero();
    }

    @Test
    void crashBeforeDeliveryLosesNothing() {
        Transfer t = start(false);
        OutboxRelay crashing = new OutboxRelay(outbox, event -> killOwnConnection(), tx);

        assertThatThrownBy(crashing::publishNext).isInstanceOf(RuntimeException.class);
        assertThat(messages(t)).isEmpty();
        assertThat(unsent()).isEqualTo(1);

        relay.drain(); // "restart"
        assertThat(messages(t)).hasSize(1);
        assertThat(unsent()).isZero();
    }

    @Test
    void crashAfterDeliveryRedeliversButProcessesOnce() {
        Transfer t = start(false);
        List<UUID> deliveries = new ArrayList<>();
        OutboxRelay crashing = new OutboxRelay(outbox, event -> {
            deliveries.add(event.eventId());
            inApp.publish(event);  // the consumer commits...
            killOwnConnection();   // ...and we die before recording "sent"
        }, tx);

        assertThatThrownBy(crashing::publishNext).isInstanceOf(RuntimeException.class);
        assertThat(messages(t)).hasSize(1);
        assertThat(unsent()).isEqualTo(1);

        OutboxRelay restarted = new OutboxRelay(outbox, event -> {
            deliveries.add(event.eventId());
            inApp.publish(event);
        }, tx);
        restarted.drain();

        assertThat(deliveries).hasSize(2);                        // at-least-once: really delivered twice
        assertThat(deliveries.get(0)).isEqualTo(deliveries.get(1));
        assertThat(messages(t)).hasSize(1);                       // but processed once
        assertThat(unsent()).isZero();
    }

    /** A failing event holds back later events of the SAME ACCOUNTS (per-account order), nothing else. */
    @Test
    void failureBacksOffAndHoldsBackOnlyThoseAccounts() {
        Transfer bad = start(true);
        transfers.complete(bad.id());
        Transfer sameWallets = start(false); // alice -> bob again: must not overtake bad's events
        String run = UUID.randomUUID().toString();
        Account cash = accounts.open("cash2:" + run, "Cash", AccountType.ASSET);
        Account carol = accounts.open("carol:" + run, "Carol", AccountType.LIABILITY);
        Account dave = accounts.open("dave:" + run, "Dave", AccountType.LIABILITY);
        journal.post("top-up", List.of(debit(cash.id(), 400), credit(carol.id(), 400)));
        Transfer unrelated = transfers.transfer(UUID.randomUUID().toString(),
                new TransferCommand(carol.id(), dave.id(), 400, "pay")).transfer();
        AtomicInteger failures = new AtomicInteger();
        new OutboxRelay(outbox, event -> {
            if (event.transferId() == bad.id()) {
                failures.incrementAndGet();
                throw new IllegalStateException("broker down");
            }
            inApp.publish(event);
        }, tx).drain();

        assertThat(failures).hasValue(1); // backed off, and everything behind it on alice/bob waited
        assertThat(messages(unrelated)).hasSize(1);
        assertThat(messages(sameWallets)).isEmpty();
        assertThat(jdbc.sql("SELECT last_error FROM outbox WHERE transfer_id = ? AND attempts = 1").param(bad.id())
                .query(String.class).single()).contains("broker down");

        jdbc.sql("UPDATE outbox SET next_attempt_at = now() WHERE sent_at IS NULL").update();
        relay.drain();
        assertThat(messages(bad)).containsExactly("Transfer of ₹4.00 is PENDING", "Transfer of ₹4.00 is COMPLETED");
        assertThat(messages(sameWallets)).hasSize(1);
    }

    @Test
    void failedConsumerIsRetriedWithoutRepeatingTheOthers() {
        AtomicInteger first = new AtomicInteger();
        AtomicInteger second = new AtomicInteger();
        InAppEventPublisher publisher = new InAppEventPublisher(List.of(
                consumer("first", first::incrementAndGet),
                consumer("second", () -> {
                    if (second.incrementAndGet() == 1) {
                        throw new IllegalStateException("fails once");
                    }
                })), jdbc, txManager);
        OutboxRelay twoConsumers = new OutboxRelay(outbox, publisher, tx);
        start(false);

        twoConsumers.drain();
        jdbc.sql("UPDATE outbox SET next_attempt_at = now() WHERE sent_at IS NULL").update();
        twoConsumers.drain();

        assertThat(first).hasValue(1);
        assertThat(second).hasValue(2);
        assertThat(unsent()).isZero();
    }

    @Test
    void parallelPublishersProcessEachEventOnce() throws Exception {
        List<Transfer> all = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            Transfer t = transfers.transfer(UUID.randomUUID().toString(),
                    new TransferCommand(alice.id(), bob.id(), 10, "pay", true)).transfer();
            transfers.complete(t.id());
            all.add(t);
        }
        // Each publisher uses two connections (relay + consumer); 4 fit in the default pool of 10.
        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                futures.add(pool.submit(relay::drain));
            }
            for (Future<?> f : futures) {
                f.get();
            }
        }
        relay.drain();
        assertThat(unsent()).isZero();
        for (Transfer t : all) {
            assertThat(messages(t)).containsExactly(
                    "Transfer of ₹0.10 is PENDING", "Transfer of ₹0.10 is COMPLETED");
        }
    }

    @Test
    void outboxCannotBeSkipped() {
        // Java: writing outside a transaction is refused.
        assertThatThrownBy(() -> outbox.add(1, new TransferChanged(1, null, "COMPLETED", 1, 2, 1, "x")))
                .isInstanceOf(IllegalTransactionStateException.class);
        // Database: an event without an outbox row cannot commit.
        Transfer t = start(false);
        long txn = journal.post("spare", List.of(debit(alice.id(), 1), credit(bob.id(), 1))).id();
        assertThatThrownBy(() -> jdbc.sql("""
                        INSERT INTO transfer_events (transfer_id, from_status, to_status, reason, ledger_transaction_id)
                        VALUES (?, 'COMPLETED', 'REVERSED', 'rogue', ?)
                        """).params(t.id(), txn).update())
                .hasMessageContaining("has no outbox row");
    }

    /** Simulates a crash: terminates the Postgres session that the relay's open transaction is using. */
    private void killOwnConnection() {
        int pid = jdbc.sql("SELECT pg_backend_pid()").query(Integer.class).single();
        TransactionTemplate other = new TransactionTemplate(txManager);
        other.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        Boolean killed = other.execute(s -> jdbc.sql("SELECT pg_terminate_backend(?, 5000)").param(pid)
                .query(Boolean.class).single());
        if (!Boolean.TRUE.equals(killed)) {
            throw new AssertionError("could not kill the relay's connection");
        }
    }

    private static EventConsumer consumer(String name, Runnable action) {
        return new EventConsumer() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public void handle(OutboxEvent event) {
                action.run();
            }
        };
    }

    private Transfer start(boolean hold) {
        return transfers.transfer(UUID.randomUUID().toString(),
                new TransferCommand(alice.id(), bob.id(), 400, "pay", hold)).transfer();
    }

    private List<String> messages(Transfer t) {
        return jdbc.sql("SELECT message FROM notifications WHERE transfer_id = ? ORDER BY id").param(t.id())
                .query(String.class).list();
    }

    private long unsent() {
        return jdbc.sql("SELECT COUNT(*) FROM outbox WHERE sent_at IS NULL").query(Long.class).single();
    }

    private long count(String table) {
        return jdbc.sql("SELECT COUNT(*) FROM " + table).query(Long.class).single();
    }
}
