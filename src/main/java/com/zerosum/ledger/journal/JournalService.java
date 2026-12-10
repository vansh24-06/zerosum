package com.zerosum.ledger.journal;

import com.zerosum.ledger.common.InvalidPostingException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Service
public class JournalService {

    private final JournalRepository journal;

    public JournalService(JournalRepository journal) {
        this.journal = journal;
    }

    /**
     * Posts a balanced set of entries as ONE database transaction.
     *
     * <p>{@code @Transactional}: Spring wraps this bean in a proxy. The proxy opens a DB
     * transaction before the method, COMMITs if it returns normally, and ROLLs BACK if a
     * RuntimeException escapes. So either the transaction row and ALL its entries are
     * saved, or none are: there is never a half-written transfer.
     */
    @Transactional
    public LedgerTransaction post(String description, List<PostingLine> lines) {
        PostingRules.validate(lines);

        Set<Long> accountIds = new HashSet<>();
        lines.forEach(l -> accountIds.add(l.accountId()));
        if (journal.countExistingAccounts(accountIds) != accountIds.size()) {
            throw new InvalidPostingException("Posting references an unknown account");
        }

        JournalRepository.TxnRow txn = journal.insertTransaction(description);
        List<LedgerTransaction.Entry> entries = new ArrayList<>(lines.size());
        // Inserting an entry share-locks its account row (foreign key check). Going in account order,
        // like TransferService does, keeps raw postings from deadlocking with transfers.
        List<PostingLine> ordered = lines.stream()
                .sorted(Comparator.comparingLong(PostingLine::accountId))
                .toList();
        for (PostingLine line : ordered) {
            entries.add(journal.insertEntry(txn.id(), line));
        }
        // On return the proxy commits; Postgres' deferred trigger re-checks the balance then.
        return new LedgerTransaction(txn.id(), txn.description(), txn.createdAt(), List.copyOf(entries));
    }

    @Transactional(readOnly = true)
    public List<LedgerTransaction.Entry> entriesForAccount(long accountId) {
        return journal.entriesForAccount(accountId);
    }

    /** A page of a statement. {@code nextCursor}: pass it as {@code cursor} for the next page; null on the last. */
    public record EntryPage(List<LedgerTransaction.Entry> entries, Long nextCursor) {
    }

    /**
     * Statement page, newest first, entries with id below {@code cursor}. Reads one row more than asked:
     * if it exists there is another page, and the cursor is the id of the last entry returned.
     */
    @Transactional(readOnly = true)
    public EntryPage entryPage(long accountId, Long cursor, int limit) {
        List<LedgerTransaction.Entry> rows = journal.entriesForAccount(accountId, cursor, limit + 1);
        if (rows.size() <= limit) {
            return new EntryPage(rows, null);
        }
        List<LedgerTransaction.Entry> page = List.copyOf(rows.subList(0, limit));
        return new EntryPage(page, page.getLast().id());
    }
}
