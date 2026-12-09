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
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.support.SendResult;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

import static com.zerosum.ledger.journal.PostingLine.credit;
import static com.zerosum.ledger.journal.PostingLine.debit;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Proof for the batched relay, against real Kafka and Postgres:
 * <ul>
 *   <li>a broker failure in the middle of a batch marks only the acknowledged events sent, and nothing for
 *       the failed event's account goes out after it;</li>
 *   <li>under concurrent writers, several relays and random broker failures, every account's stream is
 *       complete and its first deliveries are in outbox order;</li>
 *   <li>without failures, every event arrives exactly once per account: nothing lost, nothing doubled.</li>
 * </ul>
 * Broker failures are simulated by a KafkaTemplate that fails chosen records asynchronously (as a broker
 * error would arrive) and sends every other record to the real broker.
 */
@SpringBootTest(properties = {
        "ledger.events.publisher=kafka",
        "ledger.events.kafka.topic=test.batch-events",
        "ledger.events.kafka.ack-timeout=15s",
        "ledger.outbox.enabled=false",
        "ledger.outbox.batch-size=50",
        "ledger.transfers.hold-expiry.enabled=false",
        "spring.datasource.hikari.maximum-pool-size=24",
        "spring.kafka.producer.properties.max.block.ms=3000",
        "spring.kafka.producer.properties.request.timeout.ms=2000",
        "spring.kafka.producer.properties.delivery.timeout.ms=5000"})
@Import({TestcontainersConfiguration.class, KafkaTestConfiguration.class})
@Timeout(300)
class KafkaBatchPublisherTest {

    static final String TOPIC = "test.batch-events";

    @Autowired OutboxRelay relay;
    @Autowired OutboxRepository outbox;
    @Autowired ProducerFactory<String, String> producerFactory;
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
    List<KafkaEventPublisher> publishers = new ArrayList<>();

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
        publishers.forEach(KafkaEventPublisher::destroy);
    }

    /**
     * One batch: E1 a→b fails on account a's record. E2 b→a and E5 a→c come after it on account a, so they
     * must not be sent to a. E3, E4 and E6 don't touch a and go through, even though E5's record for c went
     * out before E6's (E5 stays unsent: its record for a was held back).
     */
    @Test
    void aBrokerFailureMidBatchMarksOnlyAckedEventsSent() {
        Account a = wallet("a", 10_000), b = wallet("b", 10_000), c = wallet("c", 10_000), d = wallet("d", 10_000);
        long e1 = pay(a, b), e2 = pay(b, a), e3 = pay(c, d), e4 = pay(d, c), e5 = pay(a, c), e6 = pay(c, d);
        String e1EventId = eventId(e1);
        AtomicBoolean brokerFailing = new AtomicBoolean(true);
        OutboxRelay flaky = relay(record -> brokerFailing.get() && record.key().equals(Long.toString(a.id()))
                && eventIdOf(record).equals(e1EventId));

        assertThat(flaky.publishNext()).isTrue();

        assertThat(state(e1)).isEqualTo("unsent attempts=1 error=simulated broker failure");
        assertThat(state(e2)).isEqualTo("unsent attempts=0");   // skipped, untouched
        assertThat(state(e5)).isEqualTo("unsent attempts=0");
        assertThat(state(e3)).isEqualTo("sent");
        assertThat(state(e4)).isEqualTo("sent");
        assertThat(state(e6)).isEqualTo("sent");
        // Nothing for account a reached Kafka: no later event overtook the failed one.
        Set<Long> all = Set.of(a.id(), b.id(), c.id(), d.id());
        Map<Long, List<ConsumerRecord<String, String>>> got = consume(all, 6); // E3, E4, E6: 2 records each; none for a
        assertThat(got.getOrDefault(a.id(), List.of())).isEmpty();

        // The broker recovers; the retry delivers E1, then E2 and E5, in order.
        brokerFailing.set(false);
        retryNow();
        flaky.drain();
        assertThat(List.of(state(e1), state(e2), state(e5))).containsOnly("sent");

        consumeAll(all).forEach((acct, records) -> got.computeIfAbsent(acct, k -> new ArrayList<>()).addAll(records));
        assertThat(sequences(got.get(a.id()))).containsExactly(e1, e2, e5); // no duplicates on a
        for (Account acct : List.of(a, b, c, d)) {
            assertThat(firstDeliveries(got.get(acct.id()))).as(acct.code()).isEqualTo(expectedFor(acct));
        }
    }

    /**
     * 16 writers, 3 relays (batches of 50) and a broker that fails 5% of records at random. Every account's
     * stream must hold every one of its events, first delivered in outbox order.
     */
    @Test
    void underConcurrentLoadAndRandomFailuresNothingIsLostAndOrderHolds() throws Exception {
        List<Account> wallets = wallets(6);
        AtomicBoolean failing = new AtomicBoolean(true);
        KafkaEventPublisher flaky = publisher(record -> failing.get() && ThreadLocalRandom.current().nextInt(20) == 0);
        runWorkloadWhileRelaying(wallets, () -> new OutboxRelay(outbox, flaky, tx, 50), true);

        failing.set(false);
        drainCompletely(new OutboxRelay(outbox, flaky, tx, 50));
        assertThat(jdbc.sql("SELECT COUNT(*) FROM outbox WHERE attempts > 1").query(Long.class).single())
                .as("some events really failed and were retried").isPositive();

        Map<Long, List<ConsumerRecord<String, String>>> got = consumeAll(ids(wallets));
        for (Account w : wallets) {
            assertThat(firstDeliveries(got.get(w.id()))).as(w.code()).isEqualTo(expectedFor(w));
        }
    }

    /** No failures: each account receives each of its events exactly once, in order. */
    @Test
    void withoutFailuresEveryEventArrivesExactlyOncePerAccount() throws Exception {
        List<Account> wallets = wallets(6);
        runWorkloadWhileRelaying(wallets, () -> relay, false);
        drainCompletely(relay);

        Map<Long, List<ConsumerRecord<String, String>>> got = consumeAll(ids(wallets));
        int total = 0;
        for (Account w : wallets) {
            List<Long> expected = expectedFor(w);
            assertThat(sequences(got.get(w.id()))).as(w.code()).isEqualTo(expected);
            total += expected.size();
        }
        assertThat(total).isGreaterThan(16 * 25);
    }

    // ---- workload ----

    private void runWorkloadWhileRelaying(List<Account> wallets, java.util.function.Supplier<OutboxRelay> relays,
                                          boolean resetBackoff) throws Exception {
        AtomicBoolean writing = new AtomicBoolean(true);
        try (ExecutorService pool = Executors.newFixedThreadPool(19)) {
            List<Future<?>> relayRuns = new ArrayList<>();
            for (int p = 0; p < 3; p++) {
                OutboxRelay r = relays.get();
                relayRuns.add(pool.submit(() -> {
                    while (writing.get()) {
                        r.drain();
                        if (resetBackoff) {
                            retryNow();
                        }
                        Thread.sleep(5);
                    }
                    return null;
                }));
            }
            List<Future<?>> writers = new ArrayList<>();
            for (int t = 0; t < 16; t++) {
                Random random = new Random(t);
                writers.add(pool.submit(() -> {
                    workload(wallets, random, 30);
                    return null;
                }));
            }
            for (Future<?> w : writers) {
                w.get(200, TimeUnit.SECONDS);
            }
            writing.set(false);
            for (Future<?> r : relayRuns) {
                r.get(60, TimeUnit.SECONDS);
            }
        }
    }

    /** One-step, hold+complete, hold+fail and reversals, with wallet 0 as a hot account in half the transfers. */
    private void workload(List<Account> wallets, Random random, int ops) {
        List<Transfer> completed = new ArrayList<>();
        for (int i = 0; i < ops; i++) {
            Account from = random.nextBoolean() ? wallets.getFirst() : wallets.get(1 + random.nextInt(wallets.size() - 1));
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
                // no money moved, no event written
            }
        }
    }

    private Transfer start(Account from, Account to, long paise, boolean hold) {
        return transfers.transfer(UUID.randomUUID().toString(),
                new TransferCommand(from.id(), to.id(), paise, "load", hold)).transfer();
    }

    // ---- relay helpers ----

    private OutboxRelay relay(Predicate<ProducerRecord<String, String>> fails) {
        return new OutboxRelay(outbox, publisher(fails), tx, 50);
    }

    private KafkaEventPublisher publisher(Predicate<ProducerRecord<String, String>> fails) {
        KafkaEventPublisher p = new KafkaEventPublisher(new FlakyTemplate(producerFactory, fails), json, TOPIC,
                Duration.ofSeconds(15));
        publishers.add(p);
        return p;
    }

    /** Sends to the real broker, except records the predicate picks: those fail, a moment later. */
    static final class FlakyTemplate extends KafkaTemplate<String, String> {
        private final Predicate<ProducerRecord<String, String>> fails;

        FlakyTemplate(ProducerFactory<String, String> factory, Predicate<ProducerRecord<String, String>> fails) {
            super(factory);
            this.fails = fails;
        }

        @Override
        public CompletableFuture<SendResult<String, String>> send(ProducerRecord<String, String> record) {
            if (fails.test(record)) {
                return CompletableFuture.supplyAsync(() -> {
                    throw new KafkaException("simulated broker failure");
                }, CompletableFuture.delayedExecutor(20, TimeUnit.MILLISECONDS));
            }
            return super.send(record);
        }
    }

    private void drainCompletely(OutboxRelay r) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (unsent() > 0 && System.nanoTime() < deadline) {
            retryNow();
            r.drain();
        }
        assertThat(unsent()).isZero();
    }

    private void retryNow() {
        jdbc.sql("UPDATE outbox SET next_attempt_at = now() WHERE sent_at IS NULL AND next_attempt_at > now()")
                .update();
    }

    private long unsent() {
        return jdbc.sql("SELECT COUNT(*) FROM outbox WHERE sent_at IS NULL").query(Long.class).single();
    }

    // ---- data helpers ----

    private Account wallet(String name, long paise) {
        Account w = accounts.open(name + ":" + run, name, AccountType.LIABILITY);
        journal.post("fund", List.of(debit(cash.id(), paise), credit(w.id(), paise)));
        return w;
    }

    private List<Account> wallets(int n) {
        List<Account> ws = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            ws.add(wallet("w" + i, i == 0 ? 2_000_000 : 300_000));
        }
        return ws;
    }

    private static Set<Long> ids(List<Account> ws) {
        Set<Long> ids = new java.util.HashSet<>();
        ws.forEach(w -> ids.add(w.id()));
        return ids;
    }

    /** Makes a one-step transfer; returns its outbox row id. */
    private long pay(Account from, Account to) {
        long transferId = start(from, to, 100, false).id();
        return jdbc.sql("SELECT id FROM outbox WHERE transfer_id = ?").param(transferId).query(Long.class).single();
    }

    private String eventId(long outboxId) {
        return jdbc.sql("SELECT event_id::text FROM outbox WHERE id = ?").param(outboxId).query(String.class).single();
    }

    private static String eventIdOf(ProducerRecord<String, String> record) {
        return new String(record.headers().lastHeader("eventId").value(), StandardCharsets.UTF_8);
    }

    private String state(long outboxId) {
        return jdbc.sql("""
                        SELECT CASE WHEN sent_at IS NOT NULL THEN 'sent'
                                    ELSE 'unsent attempts=' || attempts
                                         || COALESCE(' error=' || substring(last_error from 'simulated broker failure'), '')
                               END
                          FROM outbox WHERE id = ?
                        """).param(outboxId).query(String.class).single();
    }

    private List<Long> expectedFor(Account w) {
        return jdbc.sql("SELECT id FROM outbox WHERE from_account_id = ? OR to_account_id = ? ORDER BY id")
                .params(w.id(), w.id()).query(Long.class).list();
    }

    // ---- Kafka helpers ----

    private List<Long> sequences(List<ConsumerRecord<String, String>> records) {
        return records.stream()
                .map(r -> json.readValue(r.value(), KafkaEventPublisher.AccountEvent.class).sequence()).toList();
    }

    /** What a consumer that deduplicates on event id processes, in order. */
    private List<Long> firstDeliveries(List<ConsumerRecord<String, String>> records) {
        return new ArrayList<>(new LinkedHashSet<>(sequences(records)));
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

    /** Reads until at least {@code atLeast} records for these accounts arrived, then a little longer. */
    private Map<Long, List<ConsumerRecord<String, String>>> consume(Set<Long> accountIds, int atLeast) {
        Map<Long, List<ConsumerRecord<String, String>>> byAccount = new HashMap<>();
        int seen = 0;
        Instant deadline = Instant.now().plusSeconds(60);
        while (seen < atLeast && Instant.now().isBefore(deadline)) {
            seen += poll(accountIds, byAccount, Duration.ofMillis(500));
        }
        poll(accountIds, byAccount, Duration.ofSeconds(2));
        assertThat(seen).as("records received").isGreaterThanOrEqualTo(atLeast);
        return byAccount;
    }

    /** Reads everything published so far for these accounts (until the topic goes quiet). */
    private Map<Long, List<ConsumerRecord<String, String>>> consumeAll(Set<Long> accountIds) {
        Map<Long, List<ConsumerRecord<String, String>>> byAccount = new HashMap<>();
        accountIds.forEach(id -> byAccount.put(id, new ArrayList<>()));
        Instant deadline = Instant.now().plusSeconds(60);
        int quiet = 0;
        while (quiet < 3 && Instant.now().isBefore(deadline)) {
            quiet = poll(accountIds, byAccount, Duration.ofMillis(700)) == 0 ? quiet + 1 : 0;
        }
        return byAccount;
    }

    private int poll(Set<Long> accountIds, Map<Long, List<ConsumerRecord<String, String>>> into, Duration wait) {
        int n = 0;
        for (ConsumerRecord<String, String> r : consumer.poll(wait)) {
            long account = Long.parseLong(r.key());
            if (accountIds.contains(account)) {
                into.computeIfAbsent(account, k -> new ArrayList<>()).add(r);
                n++;
            }
        }
        return n;
    }
}
