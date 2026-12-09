package com.zerosum.ledger.transfer;

import com.zerosum.ledger.TestcontainersConfiguration;
import com.zerosum.ledger.account.Account;
import com.zerosum.ledger.account.AccountService;
import com.zerosum.ledger.common.AccountType;
import com.zerosum.ledger.journal.JournalService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.List;

import static com.zerosum.ledger.journal.PostingLine.credit;
import static com.zerosum.ledger.journal.PostingLine.debit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;

/** Simulates a crash at the last step, after the ledger entries were written: everything must roll back. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class TransferAtomicityTest {

    @Autowired TransferService transfers;
    @Autowired AccountService accounts;
    @Autowired JournalService journal;
    @Autowired JdbcClient jdbc;
    @MockitoSpyBean TransferRepository repository;

    @Test
    void failureAfterPostingRollsBackEverything() {
        Account cash = accounts.open("atomic:cash", "Cash", AccountType.ASSET);
        Account alice = accounts.open("atomic:alice", "Alice", AccountType.LIABILITY);
        Account bob = accounts.open("atomic:bob", "Bob", AccountType.LIABILITY);
        journal.post("top-up", List.of(debit(cash.id(), 500), credit(alice.id(), 500)));
        long txnsBefore = count("ledger_transactions");

        doThrow(new IllegalStateException("crash")).when(repository).insert(anyString(), any(), anyLong(), any());
        assertThatThrownBy(() -> transfers.transfer("crash-key",
                new TransferCommand(alice.id(), bob.id(), 200, "payment"))).hasMessage("crash");

        assertThat(accounts.balanceOf(alice.id()).balancePaise()).isEqualTo(500);
        assertThat(accounts.balanceOf(bob.id()).balancePaise()).isZero();
        assertThat(count("ledger_transactions")).isEqualTo(txnsBefore);
        assertThat(count("idempotency_keys")).isZero();
    }

    private long count(String table) {
        return jdbc.sql("SELECT COUNT(*) FROM " + table).query(Long.class).single();
    }
}
