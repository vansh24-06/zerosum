package com.minipay.ledger.transfer;

import com.minipay.ledger.account.Account;
import com.minipay.ledger.account.AccountRepository;
import com.minipay.ledger.account.AccountService;
import com.minipay.ledger.common.AccountType;
import com.minipay.ledger.common.IdempotencyConflictException;
import com.minipay.ledger.common.InsufficientFundsException;
import com.minipay.ledger.common.InvalidPostingException;
import com.minipay.ledger.common.NotFoundException;
import com.minipay.ledger.journal.JournalService;
import com.minipay.ledger.journal.LedgerTransaction;
import com.minipay.ledger.journal.PostingLine;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
public class TransferService {

    private final TransferRepository transfers;
    private final AccountRepository accountRows;
    private final AccountService accounts;
    private final JournalService journal;

    public TransferService(TransferRepository transfers, AccountRepository accountRows,
                           AccountService accounts, JournalService journal) {
        this.transfers = transfers;
        this.accountRows = accountRows;
        this.accounts = accounts;
        this.journal = journal;
    }

    /** @param replayed true if this key had already succeeded and no money moved this time */
    public record Result(Transfer transfer, boolean replayed) {
    }

    /**
     * Moves money between two wallets, at most once per idempotency key, never overdrawing.
     *
     * <p>READ COMMITTED is stated explicitly because correctness depends on it: each statement
     * gets a fresh snapshot, so the balance query sees what committed while we waited for the lock.
     * {@link JournalService#post} joins this same transaction (default REQUIRED propagation).
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result transfer(String idempotencyKey, TransferCommand cmd) {
        if (!transfers.claimKey(idempotencyKey)) {
            Transfer original = transfers.findByKey(idempotencyKey).orElseThrow();
            if (!cmd.matches(original)) {
                throw new IdempotencyConflictException("Idempotency-Key was already used for a different transfer");
            }
            return new Result(original, true);
        }

        if (cmd.fromAccountId() == cmd.toAccountId()) {
            throw new InvalidPostingException("Cannot transfer to the same account");
        }

        // Lock first, check the balance second. The other way round is the double-spend bug.
        List<Account> locked = accountRows.lockInIdOrder(List.of(cmd.fromAccountId(), cmd.toAccountId()));
        if (locked.size() != 2) {
            throw new InvalidPostingException("Transfer references an unknown account");
        }
        if (locked.stream().anyMatch(a -> a.type() != AccountType.LIABILITY)) {
            throw new InvalidPostingException("Transfers are only allowed between wallets (LIABILITY accounts)");
        }
        if (accounts.balanceOf(cmd.fromAccountId()).balancePaise() < cmd.amountPaise()) {
            throw new InsufficientFundsException("Insufficient funds in account " + cmd.fromAccountId());
        }

        LedgerTransaction posted = journal.post(cmd.description(), List.of(
                PostingLine.debit(cmd.fromAccountId(), cmd.amountPaise()),
                PostingLine.credit(cmd.toAccountId(), cmd.amountPaise())));
        return new Result(transfers.insert(idempotencyKey, cmd, posted.id()), false);
    }

    @Transactional(readOnly = true)
    public Transfer get(long id) {
        return transfers.findById(id)
                .orElseThrow(() -> new NotFoundException("Transfer " + id + " not found"));
    }
}
