package com.minipay.ledger.journal;

import com.minipay.ledger.TestcontainersConfiguration;
import com.minipay.ledger.account.Account;
import com.minipay.ledger.account.AccountService;
import com.minipay.ledger.common.AccountType;
import com.minipay.ledger.common.InvalidPostingException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

import static com.minipay.ledger.journal.PostingLine.credit;
import static com.minipay.ledger.journal.PostingLine.debit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Phase 1 proof, against a real Postgres:
 * <ol>
 *   <li>balance = sum of entries, for every account, after a realistic series of postings</li>
 *   <li>the whole ledger balances (total debits = total credits) and the accounting equation holds</li>
 *   <li>unbalanced postings are rejected by Java AND by the database, and leave no trace</li>
 *   <li>the ledger is append-only: UPDATE / DELETE / TRUNCATE are refused by the database</li>
 * </ol>
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class Phase1LedgerTest {

    @Autowired AccountService accounts;
    @Autowired JournalService journal;
    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate tx;

    Account cash, alice, bob, fees;

    @BeforeEach
    void openAccounts() {
        // Unique codes so tests never collide in the shared database. (We can't wipe the
        // tables between tests: they are append-only, which is exactly the point.)
        String run = UUID.randomUUID().toString().substring(0, 8);
        cash = accounts.open("bank:cash:" + run, "Bank settlement cash", AccountType.ASSET);
        alice = accounts.open("wallet:alice:" + run, "Alice's wallet", AccountType.LIABILITY);
        bob = accounts.open("wallet:bob:" + run, "Bob's wallet", AccountType.LIABILITY);
        fees = accounts.open("income:fees:" + run, "Fee income", AccountType.INCOME);
    }

    @Test
    void balanceIsTheSumOfEntries() {
        // Alice tops up ₹1000.00: the bank receives cash (asset up) and now owes Alice (liability up).
        journal.post("Alice top-up", List.of(debit(cash.id(), 100_000), credit(alice.id(), 100_000)));
        // Alice pays Bob ₹250.00 plus a ₹0.50 fee.
        journal.post("Alice -> Bob", List.of(
                debit(alice.id(), 25_050), credit(bob.id(), 25_000), credit(fees.id(), 50)));
        // Bob tops up ₹10.00.
        journal.post("Bob top-up", List.of(debit(cash.id(), 1_000), credit(bob.id(), 1_000)));

        assertThat(balance(cash)).isEqualTo(101_000);
        assertThat(balance(alice)).isEqualTo(74_950);
        assertThat(balance(bob)).isEqualTo(26_000);
        assertThat(balance(fees)).isEqualTo(50);

        // Recompute every balance independently, straight from the entries table.
        for (Account a : List.of(cash, alice, bob, fees)) {
            long debits = sumFor(a, "DEBIT");
            long credits = sumFor(a, "CREDIT");
            long expected = a.type().normalSide().name().equals("DEBIT") ? debits - credits : credits - debits;
            assertThat(balance(a)).as(a.code()).isEqualTo(expected);
        }

        // Accounting equation for this little book: Assets = Liabilities + Income.
        assertThat(balance(cash)).isEqualTo(balance(alice) + balance(bob) + balance(fees));
    }

    @Test
    void wholeLedgerAlwaysBalances() {
        journal.post("top-up", List.of(debit(cash.id(), 5_00), credit(alice.id(), 5_00)));
        journal.post("pay", List.of(debit(alice.id(), 3_00), credit(bob.id(), 3_00)));

        // Trial balance across EVERY entry ever written (including other tests' data).
        long totalDebits = jdbc.sql("SELECT COALESCE(SUM(amount_paise),0) FROM ledger_entries WHERE direction='DEBIT'")
                .query(Long.class).single();
        long totalCredits = jdbc.sql("SELECT COALESCE(SUM(amount_paise),0) FROM ledger_entries WHERE direction='CREDIT'")
                .query(Long.class).single();
        assertThat(totalDebits).isPositive().isEqualTo(totalCredits);

        // And per transaction, not just in aggregate.
        long unbalancedTxns = jdbc.sql("""
                        SELECT COUNT(*) FROM (
                          SELECT transaction_id
                            FROM ledger_entries
                           GROUP BY transaction_id
                          HAVING SUM(CASE direction WHEN 'DEBIT' THEN amount_paise ELSE -amount_paise END) <> 0
                        ) t
                        """).query(Long.class).single();
        assertThat(unbalancedTxns).isZero();
    }

    @Test
    void unbalancedPostingIsRejectedAndLeavesNoTrace() {
        long txnsBefore = count("ledger_transactions");
        long entriesBefore = count("ledger_entries");

        assertThatThrownBy(() -> journal.post("bad", List.of(debit(cash.id(), 1_000), credit(alice.id(), 999))))
                .isInstanceOf(InvalidPostingException.class);
        assertThatThrownBy(() -> journal.post("unknown account", List.of(debit(cash.id(), 1_000), credit(999_999_999L, 1_000))))
                .isInstanceOf(InvalidPostingException.class);

        assertThat(count("ledger_transactions")).isEqualTo(txnsBefore);
        assertThat(count("ledger_entries")).isEqualTo(entriesBefore);
        assertThat(balance(cash)).isZero();
    }

    @Test
    void databaseRejectsUnbalancedTransactionEvenIfJavaIsBypassed() {
        long txnsBefore = count("ledger_transactions");
        long entriesBefore = count("ledger_entries");

        // Simulate a buggy code path / manual SQL that skips PostingRules entirely.
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            long txnId = jdbc.sql("INSERT INTO ledger_transactions (description) VALUES ('rogue') RETURNING id")
                    .query(Long.class).single();
            jdbc.sql("INSERT INTO ledger_entries (transaction_id, account_id, direction, amount_paise) VALUES (?, ?, 'DEBIT', 1000)")
                    .params(txnId, cash.id()).update();
            // Each INSERT succeeds... the deferred trigger only fires at COMMIT.
        }))
                .rootCause()
                .hasMessageContaining("unbalanced");

        // Commit failed, so the whole DB transaction rolled back: not even the header row survives.
        assertThat(count("ledger_transactions")).isEqualTo(txnsBefore);
        assertThat(count("ledger_entries")).isEqualTo(entriesBefore);
    }

    @Test
    void ledgerIsAppendOnly() {
        LedgerTransaction posted = journal.post("top-up", List.of(debit(cash.id(), 700), credit(alice.id(), 700)));
        long entryId = posted.entries().getFirst().id();

        assertThatThrownBy(() -> jdbc.sql("UPDATE ledger_entries SET amount_paise = 1 WHERE id = ?").param(entryId).update())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM ledger_entries WHERE id = ?").param(entryId).update())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.sql("UPDATE ledger_transactions SET description = 'edited' WHERE id = ?").param(posted.id()).update())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.sql("TRUNCATE ledger_entries CASCADE").update())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("append-only");

        // History is intact.
        assertThat(balance(cash)).isEqualTo(700);
        assertThat(balance(alice)).isEqualTo(700);
    }

    private long balance(Account a) {
        return accounts.balanceOf(a.id()).balancePaise();
    }

    private long sumFor(Account a, String direction) {
        return jdbc.sql("SELECT COALESCE(SUM(amount_paise),0) FROM ledger_entries WHERE account_id = ? AND direction = ?")
                .params(a.id(), direction).query(Long.class).single();
    }

    private long count(String table) {
        return jdbc.sql("SELECT COUNT(*) FROM " + table).query(Long.class).single();
    }
}
