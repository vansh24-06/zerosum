package com.zerosum.ledger.outbox;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Sends each outbox event to Kafka as one record per wallet it touches (payer and payee), keyed by
 * account id. Kafka keeps records with the same key in one partition, in the order they were written,
 * so each account's history is one ordered stream.
 *
 * <p>Returns only after the broker has ACKNOWLEDGED every record ({@code acks=all}: written to all in-sync
 * replicas). Only then does {@link OutboxRelay} mark the row sent. A failure or timeout throws, so the
 * row stays unsent and is retried: at-least-once. A crash between ack and "sent" sends it again, so
 * consumers must deduplicate on the {@code eventId} header.
 */
@Component
@ConditionalOnProperty(name = "ledger.events.publisher", havingValue = "kafka")
public class KafkaEventPublisher implements EventPublisher {

    /** What consumers read. {@code sequence} increases per account; a repeat of one already seen is a duplicate. */
    public record AccountEvent(UUID eventId, long sequence, long accountId, String eventType,
                               TransferChanged transfer) {
    }

    private final KafkaTemplate<String, String> kafka;
    private final JsonMapper json;
    private final String topic;
    private final Duration ackTimeout;

    public KafkaEventPublisher(KafkaTemplate<String, String> kafka, JsonMapper json,
                               @Value("${ledger.events.kafka.topic}") String topic,
                               @Value("${ledger.events.kafka.ack-timeout:30s}") Duration ackTimeout) {
        this.kafka = kafka;
        this.json = json;
        this.topic = topic;
        this.ackTimeout = ackTimeout;
    }

    @Override
    public void publish(OutboxEvent event) {
        TransferChanged change = json.readValue(event.payload(), TransferChanged.class);
        List<CompletableFuture<SendResult<String, String>>> acks = new ArrayList<>();
        for (long accountId : event.accountIds()) {
            AccountEvent value = new AccountEvent(event.eventId(), event.id(), accountId, event.eventType(), change);
            ProducerRecord<String, String> record =
                    new ProducerRecord<>(topic, Long.toString(accountId), json.writeValueAsString(value));
            record.headers().add("eventId", event.eventId().toString().getBytes(StandardCharsets.UTF_8));
            record.headers().add("eventType", event.eventType().getBytes(StandardCharsets.UTF_8));
            acks.add(kafka.send(record));
        }
        // Both records go out together (usually to different partitions), then we wait for both acks.
        for (CompletableFuture<SendResult<String, String>> ack : acks) {
            awaitAck(ack, event);
        }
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
