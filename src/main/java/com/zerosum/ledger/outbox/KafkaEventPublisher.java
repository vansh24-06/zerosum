package com.zerosum.ledger.outbox;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Sends each outbox event to Kafka as one record per wallet it touches (payer and payee), keyed by
 * account id. Kafka keeps records with the same key in one partition, in the order they were written,
 * so each account's history is one ordered stream.
 *
 * <p>An event counts as delivered only when the broker has ACKNOWLEDGED all its records ({@code acks=all}:
 * written to all in-sync replicas). Only then does {@link OutboxRelay} mark it sent. A failure or timeout
 * leaves it unsent for a retry: at-least-once. Consumers deduplicate on the {@code eventId} header.
 *
 * <p><b>Batches.</b> {@link #publishAll} sends a whole batch without waiting between records, then waits
 * once for all acks. Records for DIFFERENT accounts are all in flight together. Records for the SAME account
 * are chained: each is handed to the producer only after the previous one for that account is acked.
 * Why: the idempotent producer keeps a partition in order across its own retries, but if a record fails
 * for good (say its delivery timeout expires) a later one for the same key can still succeed, and our retry
 * of the failed one would then land after it. Chaining means a failure stops that account's later records
 * from going out at all, so first deliveries per account are always in order.
 */
@Component
@ConditionalOnProperty(name = "ledger.events.publisher", havingValue = "kafka")
public class KafkaEventPublisher implements EventPublisher, DisposableBean {

    /** What consumers read. {@code sequence} increases per account; a repeat of one already seen is a duplicate. */
    public record AccountEvent(UUID eventId, long sequence, long accountId, String eventType,
                               TransferChanged transfer) {
    }

    /** Marks a record that was never sent because an earlier record for its account failed. */
    private static final class Skipped extends RuntimeException {
        Skipped() {
            super("skipped: an earlier event for this account failed", null, false, false);
        }
    }

    private final KafkaTemplate<String, String> kafka;
    private final JsonMapper json;
    private final String topic;
    private final Duration ackTimeout;
    /** Hands chained records to the producer, off Kafka's I/O thread (which must never block on a send). */
    private final ExecutorService chain = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "outbox-kafka-chain");
        t.setDaemon(true);
        return t;
    });

    public KafkaEventPublisher(KafkaTemplate<String, String> kafka, JsonMapper json,
                               @Value("${ledger.events.kafka.topic}") String topic,
                               @Value("${ledger.events.kafka.ack-timeout:30s}") Duration ackTimeout) {
        this.kafka = kafka;
        this.json = json;
        this.topic = topic;
        this.ackTimeout = ackTimeout;
    }

    /** One event, waiting for its acks. */
    @Override
    public void publish(OutboxEvent event) {
        TransferChanged change = json.readValue(event.payload(), TransferChanged.class);
        List<CompletableFuture<SendResult<String, String>>> acks = new ArrayList<>();
        for (long accountId : event.accountIds()) {
            acks.add(kafka.send(record(event, accountId, change)));
        }
        // Both records go out together (usually to different partitions), then we wait for both acks.
        for (CompletableFuture<SendResult<String, String>> ack : acks) {
            awaitAck(ack, event);
        }
    }

    @Override
    public BatchResult publishAll(List<OutboxEvent> events) {
        AtomicBoolean open = new AtomicBoolean(true);
        Map<Long, CompletableFuture<SendResult<String, String>>> lastForAccount = new HashMap<>();
        Map<Long, List<CompletableFuture<SendResult<String, String>>>> acksByEvent = new LinkedHashMap<>();

        for (OutboxEvent event : events) {
            List<CompletableFuture<SendResult<String, String>>> acks = new ArrayList<>();
            TransferChanged change;
            try {
                change = json.readValue(event.payload(), TransferChanged.class);
            } catch (RuntimeException e) {
                change = null;
                acks.add(CompletableFuture.failedFuture(e));
            }
            for (long accountId : event.accountIds()) {
                CompletableFuture<SendResult<String, String>> ack;
                if (change == null) {
                    ack = CompletableFuture.failedFuture(new Skipped()); // block this account's later events
                } else {
                    ProducerRecord<String, String> record = record(event, accountId, change);
                    CompletableFuture<SendResult<String, String>> previous = lastForAccount.get(accountId);
                    ack = previous == null
                            ? send(record)
                            : previous.handleAsync((ok, error) -> error == null && open.get()
                                    ? send(record)
                                    : CompletableFuture.<SendResult<String, String>>failedFuture(new Skipped()),
                                    chain).thenCompose(f -> f);
                }
                lastForAccount.put(accountId, ack);
                acks.add(ack);
            }
            acksByEvent.put(event.id(), acks);
        }

        awaitAll(acksByEvent);
        open.set(false); // anything still waiting in a chain after the deadline is not sent

        List<Long> sent = new ArrayList<>();
        Map<Long, String> failed = new LinkedHashMap<>();
        acksByEvent.forEach((id, acks) -> {
            String error = null;
            boolean skipped = false;
            for (CompletableFuture<SendResult<String, String>> ack : acks) {
                if (!ack.isDone()) {
                    error = "Kafka did not acknowledge within " + ackTimeout;
                } else if (ack.isCompletedExceptionally()) {
                    Throwable cause = cause(ack);
                    if (cause instanceof Skipped) {
                        skipped = true;
                    } else {
                        error = String.valueOf(cause);
                    }
                }
            }
            if (error != null) {
                failed.put(id, error);
            } else if (!skipped) {
                sent.add(id);
            }
        });
        return new BatchResult(sent, failed);
    }

    @Override
    public void destroy() {
        chain.shutdownNow();
    }

    private CompletableFuture<SendResult<String, String>> send(ProducerRecord<String, String> record) {
        try {
            return kafka.send(record);
        } catch (RuntimeException e) { // e.g. metadata unavailable within max.block.ms
            return CompletableFuture.failedFuture(e);
        }
    }

    private ProducerRecord<String, String> record(OutboxEvent event, long accountId, TransferChanged change) {
        AccountEvent value = new AccountEvent(event.eventId(), event.id(), accountId, event.eventType(), change);
        ProducerRecord<String, String> record =
                new ProducerRecord<>(topic, Long.toString(accountId), json.writeValueAsString(value));
        record.headers().add("eventId", event.eventId().toString().getBytes(StandardCharsets.UTF_8));
        record.headers().add("eventType", event.eventType().getBytes(StandardCharsets.UTF_8));
        return record;
    }

    /** Waits until every ack has arrived or failed, or the deadline passes. */
    private void awaitAll(Map<Long, List<CompletableFuture<SendResult<String, String>>>> acksByEvent) {
        CompletableFuture<?>[] all = acksByEvent.values().stream().flatMap(List::stream)
                .toArray(CompletableFuture[]::new);
        try {
            CompletableFuture.allOf(all).get(ackTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException | TimeoutException e) {
            // Some failed or are late: classified per event by the caller.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** The real error behind a failed future, through any CompletionException wrappers. */
    private static Throwable cause(CompletableFuture<?> failed) {
        Throwable t;
        try {
            failed.join();
            return null;
        } catch (RuntimeException e) {
            t = e;
        }
        while ((t instanceof CompletionException || t instanceof ExecutionException) && t.getCause() != null) {
            t = t.getCause();
        }
        return t;
    }

    private void awaitAck(CompletableFuture<SendResult<String, String>> ack, OutboxEvent event) {
        try {
            ack.get(ackTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for Kafka ack of event " + event.eventId(), e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("Kafka did not acknowledge event " + event.eventId(), e);
        }
    }
}
