package com.zerosum.ledger.outbox;

import com.zerosum.ledger.KafkaTestConfiguration;
import com.zerosum.ledger.TestcontainersConfiguration;
import com.zerosum.ledger.account.Account;
import com.zerosum.ledger.account.AccountService;
import com.zerosum.ledger.common.AccountType;
import com.zerosum.ledger.common.InsufficientFundsException;
import com.zerosum.ledger.journal.JournalService;
import com.zerosum.ledger.transfer.Transfer;
import com.zerosum.ledger.transfer.TransferCommand;
import com.zerosum.ledger.transfer.TransferService;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.zerosum.ledger.journal.PostingLine.credit;
import static com.zerosum.ledger.journal.PostingLine.debit;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Hardening proof for the Kafka publisher, against a real broker (Testcontainers) and real Postgres:
 * <ul>
 *   <li>no event is lost: every outbox event reaches Kafka once for each wallet it touches;</li>
 *   <li>none is reordered: each account's records come in outbox order, even with transfers and several
 *       publishers running concurrently, and a redelivered duplicate never appears after a newer event;</li>
 *   <li>a row is marked sent only after the broker's ack: with the broker down, nothing is marked.</li>
 * </ul>
 * The background relay is off; tests drive it. Producer timeouts are short so "broker down" fails fast.
 */
@SpringBootTest(properties = {
        "ledger.events.publisher=kafka",
        "ledger.events.kafka.topic=test.account-events",
        "ledger.events.kafka.ack-timeout=15s",
        "ledger.outbox.enabled=false",
        "ledger.transfers.hold-expiry.enabled=false",
        "spring.datasource.hikari.maximum-pool-size=24",
        "spring.kafka.producer.properties.max.block.ms=3000",
        "spring.kafka.producer.properties.request.timeout.ms=2000",
        "spring.kafka.producer.properties.delivery.timeout.ms=5000"})
@Import({TestcontainersConfiguration.class, KafkaTestConfiguration.class})
@Timeout(300)
class KafkaPublisherTest {

    static final String TOPIC = "test.account-events";

    @Autowired OutboxRelay relay;
    @Autowired OutboxRepository outbox;
    @Autowired EventPublisher publisher;
    @Autowired TransferService transfers;
    @Autowired AccountService accounts;
    @Autowired JournalService journal;
    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired JsonMapper json;
    @Autowired KafkaContainer kafka;

    KafkaConsumer<String, String> consumer;
    Account cash;
    String run;

    @BeforeEach
    void setUp() {
        relay.drain();
        run = UUID.randomUUID().toString().substring(0, 8);
        cash = accounts.open("cash:" + run, "Cash", AccountType.ASSET);
        consumer = newConsumer();
    }

    @AfterEach
    void tearDown() {
        consumer.close();
    }

    @Test
    void usesTheKafkaPublisher() {
        assertThat(publisher).isInstanceOf(KafkaEventPublisher.class);
    }

    @Test
    void recordsAreKeyedByAccountAndCarryTheEvent() {
        Account a = wallet("a", 1_000);
        Account b = wallet("b", 0);
        Transfer t = transfers.transfer(UUID.randomUUID().toString(), new TransferCommand(a.id(), b.id(), 250, "x"))
                .transfer();
        relay.drain();

        Map<Long, List<ConsumerRecord<String, String>>> got = consume(Set.of(a.id(), b.id()), 2);
        for (Account acct : List.of(a, b)) {
            ConsumerRecord<String, String> r = got.get(acct.id()).getFirst();
            KafkaEventPublisher.AccountEvent e = json.readValue(r.value(), KafkaEventPublisher.AccountEvent.class);
            assertThat(r.key()).isEqualTo(Long.toString(acct.id()));
            assertThat(e.accountId()).isEqualTo(acct.id());
            assertThat(e.eventType()).isEqualTo("transfer.completed");
            assertThat(e.transfer().transferId()).isEqualTo(t.id());
            assertThat(e.transfer().amountPaise()).isEqualTo(250);
            assertThat(new String(r.headers().lastHeader("eventId").value())).isEqualTo(e.eventId().toString());
        }
    }

    /**
     * 16 threads move money around 5 wallets (one-step, hold+complete, hold+fail, reversals) while 3
     * publishers drain the outbox at the same time. Afterwards, each account's Kafka stream must hold
     * exactly its outbox events, in outbox order.
     */
    @Test
    void noEventIsLostOrReorderedPerAccount() throws Exception {
        List<Account> wallets = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            wallets.add(wallet("w" + i, 500_000));
        }
        AtomicBoolean workDone = new AtomicBoolean();
        List<Future<?>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(19)) {
            for (int p = 0; p < 3; p++) {
                futures.add(pool.submit(() -> {
                    while (!workDone.get()) {
                        relay.drain();
                        Thread.sleep(5);
                    }
                    return null;
                }));
            }
            List<Future<?>> workers = new ArrayList<>();
            for (int t = 0; t < 16; t++) {
                Random random = new Random(t);
                workers.add(pool.submit(() -> {
                    workload(wallets, random, 25);
                    return null;
                }));
            }
            for (Future<?> w : workers) {
                w.get(200, TimeUnit.SECONDS);
            }
            workDone.set(true);
            for (Future<?> f : futures) {
                f.get(60, TimeUnit.SECONDS);
            }
        }
        relay.drain();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM outbox WHERE sent_at IS NULL").query(Long.class).single()).isZero();

        Map<Long, List<Long>> expected = expectedPerAccount(wallets);
        int expectedRecords = expected.values().stream().mapToInt(List::size).sum();
        assertThat(expectedRecords).isGreaterThan(16 * 25); // the workload really produced events

        Map<Long, List<ConsumerRecord<String, String>>> got = consume(expected.keySet(), expectedRecords);
        for (Account w : wallets) {
            assertInOrderAndComplete(w.id(), got.get(w.id()), expected.get(w.id()));
        }
    }

    /** Kafka acked, then the relay "crashed" before recording it: sent again, and still in order. */
    @Test
    void redeliveryAfterAckIsADuplicateNotAReorder() {
        Account a = wallet("a", 1_000);
        Account b = wallet("b", 0);
        Transfer first = transfers.transfer(UUID.randomUUID().toString(),
                new TransferCommand(a.id(), b.id(), 100, "first")).transfer();
        transfers.transfer(UUID.randomUUID().toString(), new TransferCommand(b.id(), a.id(), 50, "second"));
        AtomicInteger crashes = new AtomicInteger();

        new OutboxRelay(outbox, event -> {
            publisher.publish(event);                  // acked by Kafka...
            if (event.transferId() == first.id() && crashes.getAndIncrement() == 0) {
                throw new IllegalStateException("crash before marking sent"); // ...but not marked sent
            }
        }, tx).drain();
        // The second transfer touches the same accounts, so it waited behind the failed first one.
        assertThat(unsentFor(a)).isEqualTo(2);

        jdbc.sql("UPDATE outbox SET next_attempt_at = now() WHERE sent_at IS NULL").update();
        relay.drain();
        assertThat(unsentFor(a)).isZero();

        Map<Long, List<Long>> expected = expectedPerAccount(List.of(a, b));
        // 2 events x 2 accounts, plus the first event redelivered to both accounts.
        Map<Long, List<ConsumerRecord<String, String>>> got = consume(expected.keySet(), 6);
        for (Account acct : List.of(a, b)) {
            assertThat(got.get(acct.id())).hasSize(3);
            assertInOrderAndComplete(acct.id(), got.get(acct.id()), expected.get(acct.id()));
        }
    }

    /** With the broker unreachable nothing is marked sent; once it is back, everything arrives. */
    @Test
    void notMarkedSentUntilTheBrokerAcks() {
        Account a = wallet("a", 1_000);
        Account b = wallet("b", 0);
        transfers.transfer(UUID.randomUUID().toString(), new TransferCommand(a.id(), b.id(), 300, "x"));

        kafka.getDockerClient().pauseContainerCmd(kafka.getContainerId()).exec();
        try {
            assertThat(relay.publishNext()).isTrue();  // it tried...
        } finally {
            kafka.getDockerClient().unpauseContainerCmd(kafka.getContainerId()).exec();
        }
        // ...and failed: still unsent, with the error recorded for the retry.
        assertThat(jdbc.sql("""
                        SELECT COUNT(*) FROM outbox
                         WHERE from_account_id = ? AND sent_at IS NULL AND attempts = 1 AND last_error IS NOT NULL
                        """).param(a.id()).query(Long.class).single()).isEqualTo(1);

        jdbc.sql("UPDATE outbox SET next_attempt_at = now() WHERE sent_at IS NULL").update();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (unsentFor(a) > 0 && System.nanoTime() < deadline) {
            relay.drain(); // the producer may need a moment to reconnect; failures just back off and retry
            jdbc.sql("UPDATE outbox SET next_attempt_at = now() WHERE sent_at IS NULL").update();
        }
        assertThat(unsentFor(a)).isZero();

        Map<Long, List<Long>> expected = expectedPerAccount(List.of(a, b));
        Map<Long, List<ConsumerRecord<String, String>>> got = consume(expected.keySet(), 2);
        for (Account acct : List.of(a, b)) {
            assertInOrderAndComplete(acct.id(), got.get(acct.id()), expected.get(acct.id()));
        }
    }

    // ---- assertions ----

    /**
     * Records for one account, in partition order, must be: every expected outbox id, in increasing order,
     * where a duplicate may only repeat the event right before it (a redelivery), never an older one.
     */
    private void assertInOrderAndComplete(long accountId, List<ConsumerRecord<String, String>> records,
                                          List<Long> expectedOutboxIds) {
        List<Long> sequence = records.stream()
                .map(r -> json.readValue(r.value(), KafkaEventPublisher.AccountEvent.class).sequence())
                .toList();
        assertThat(sequence).as("account %d never goes backwards", accountId).isSorted();
        assertThat(new ArrayList<>(new LinkedHashSet<>(sequence))).as("account %d gets every event once, in order",
                accountId).isEqualTo(expectedOutboxIds);
        assertThat(records).extracting(ConsumerRecord::partition).as("one partition per account").containsOnly(
                records.getFirst().partition());
    }

    private Map<Long, List<Long>> expectedPerAccount(List<Account> wallets) {
        Map<Long, List<Long>> expected = new HashMap<>();
        for (Account w : wallets) {
            expected.put(w.id(), jdbc.sql("""
                            SELECT id FROM outbox WHERE from_account_id = ? OR to_account_id = ? ORDER BY id
                            """).params(w.id(), w.id()).query(Long.class).list());
        }
        return expected;
    }

    // ---- workload ----

    private void workload(List<Account> wallets, Random random, int ops) {
        List<Transfer> completed = new ArrayList<>();
        for (int i = 0; i < ops; i++) {
            Account from = wallets.get(random.nextInt(wallets.size()));
            Account to = wallets.get((wallets.indexOf(from) + 1 + random.nextInt(wallets.size() - 1)) % wallets.size());
            long paise = 1 + random.nextInt(1_000);
            try {
                switch (random.nextInt(4)) {
                    case 0 -> completed.add(start(from, to, paise, false));
                    case 1 -> completed.add(transfers.complete(start(from, to, paise, true).id()));
                    case 2 -> transfers.fail(start(from, to, paise, true).id(), "cancelled");
                    default -> {
                        if (!completed.isEmpty()) {
                            transfers.reverse(completed.remove(random.nextInt(completed.size())).id(), "refund");
                        }
                    }
                }
            } catch (InsufficientFundsException ignored) {
                // fine: no money moved, no event written
            }
        }
    }

    private Transfer start(Account from, Account to, long paise, boolean hold) {
        return transfers.transfer(UUID.randomUUID().toString(),
                new TransferCommand(from.id(), to.id(), paise, "load", hold)).transfer();
    }

    // ---- helpers ----

    private Account wallet(String name, long paise) {
        Account w = accounts.open(name + ":" + run, name, AccountType.LIABILITY);
        if (paise > 0) {
            journal.post("fund", List.of(debit(cash.id(), paise), credit(w.id(), paise)));
        }
        return w;
    }

    private long unsentFor(Account a) {
        return jdbc.sql("""
                        SELECT COUNT(*) FROM outbox
                         WHERE sent_at IS NULL AND (from_account_id = ? OR to_account_id = ?)
                        """).params(a.id(), a.id()).query(Long.class).single();
    }

    private KafkaConsumer<String, String> newConsumer() {
        Properties p = new Properties();
        p.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers());
        p.put(ConsumerConfig.GROUP_ID_CONFIG, "test-" + UUID.randomUUID());
        p.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        p.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        p.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        p.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        KafkaConsumer<String, String> c = new KafkaConsumer<>(p);
        c.subscribe(List.of(TOPIC));
        return c;
    }

    /** Reads the topic from the start until {@code atLeast} records for these accounts have arrived. */
    private Map<Long, List<ConsumerRecord<String, String>>> consume(Set<Long> accountIds, int atLeast) {
        Map<Long, List<ConsumerRecord<String, String>>> byAccount = new HashMap<>();
        accountIds.forEach(id -> byAccount.put(id, new ArrayList<>()));
        int seen = 0;
        Instant deadline = Instant.now().plusSeconds(60);
        while (seen < atLeast && Instant.now().isBefore(deadline)) {
            for (ConsumerRecord<String, String> r : consumer.poll(Duration.ofMillis(500))) {
                List<ConsumerRecord<String, String>> list = byAccount.get(Long.parseLong(r.key()));
                if (list != null) {
                    list.add(r);
                    seen++;
                }
            }
        }
        // Give any unexpected extra records a moment to show up, so "exactly" checks are meaningful.
        for (ConsumerRecord<String, String> r : consumer.poll(Duration.ofSeconds(2))) {
            List<ConsumerRecord<String, String>> list = byAccount.get(Long.parseLong(r.key()));
            if (list != null) {
                list.add(r);
                seen++;
            }
        }
        assertThat(seen).as("records received").isGreaterThanOrEqualTo(atLeast);
        return byAccount;
    }
}
