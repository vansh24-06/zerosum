package com.zerosum.ledger.outbox;

import com.zerosum.ledger.TestcontainersConfiguration;
import com.zerosum.ledger.account.AccountService;
import com.zerosum.ledger.common.AccountType;
import com.zerosum.ledger.journal.JournalService;
import com.zerosum.ledger.transfer.TransferCommand;
import com.zerosum.ledger.transfer.TransferService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static com.zerosum.ledger.journal.PostingLine.credit;
import static com.zerosum.ledger.journal.PostingLine.debit;
import static org.awaitility.Awaitility.await;

/** The background publisher runs by default, with nobody calling it. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class OutboxSchedulerTest {

    @Autowired TransferService transfers;
    @Autowired AccountService accounts;
    @Autowired JournalService journal;
    @Autowired JdbcClient jdbc;

    @Test
    void publishesInTheBackground() {
        String run = UUID.randomUUID().toString();
        long cash = accounts.open("cash:" + run, "Cash", AccountType.ASSET).id();
        long alice = accounts.open("alice:" + run, "Alice", AccountType.LIABILITY).id();
        long bob = accounts.open("bob:" + run, "Bob", AccountType.LIABILITY).id();
        journal.post("top-up", List.of(debit(cash, 500), credit(alice, 500)));
        long id = transfers.transfer(run, new TransferCommand(alice, bob, 500, "pay")).transfer().id();

        await().atMost(Duration.ofSeconds(20)).until(() -> jdbc.sql("""
                        SELECT COUNT(*) FROM notifications n JOIN outbox o ON o.event_id = n.event_id
                         WHERE n.transfer_id = ? AND o.sent_at IS NOT NULL
                        """).param(id).query(Long.class).single() == 1);
    }
}
