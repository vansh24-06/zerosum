package com.minipay.ledger.outbox;

import com.minipay.ledger.common.Paise;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Example consumer: stores a notification for each transfer change. */
@Component
public class NotificationConsumer implements EventConsumer {

    private final JdbcClient jdbc;
    private final JsonMapper json;

    public NotificationConsumer(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Override
    public String name() {
        return "notifications";
    }

    @Override
    public void handle(OutboxEvent event) {
        TransferChanged change = json.readValue(event.payload(), TransferChanged.class);
        jdbc.sql("INSERT INTO notifications (event_id, transfer_id, message) VALUES (:eventId, :transferId, :message)")
                .param("eventId", event.eventId())
                .param("transferId", change.transferId())
                .param("message", "Transfer of %s is %s".formatted(
                        Paise.format(change.amountPaise()), change.toStatus()))
                .update();
    }
}
