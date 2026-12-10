package com.zerosum.ledger.transfer;

import com.zerosum.ledger.account.Account;
import com.zerosum.ledger.account.AccountRepository;
import com.zerosum.ledger.account.AccountService;
import com.zerosum.ledger.common.AccountType;
import com.zerosum.ledger.common.IdempotencyConflictException;
import com.zerosum.ledger.common.IllegalTransitionException;
import com.zerosum.ledger.common.InsufficientFundsException;
import com.zerosum.ledger.common.InvalidPostingException;
import com.zerosum.ledger.common.NotFoundException;
import com.zerosum.ledger.common.Page;
import com.zerosum.ledger.journal.JournalService;
import com.zerosum.ledger.journal.PostingLine;
import com.zerosum.ledger.outbox.OutboxRepository;
import com.zerosum.ledger.outbox.TransferChanged;
import com.zerosum.ledger.risk.RiskRefusedException;
import com.zerosum.ledger.risk.RiskService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * Creates transfers and moves them through {@link TransferStatus}. Each step posts to the ledger and
 * appends an event in ONE transaction. READ COMMITTED is explicit because correctness depends on it:
 * each statement after a lock sees what committed while we waited.
 */
@Service
public class TransferService {

    static final String IN_FLIGHT_CODE = "system:transfers-in-flight";
    public static final String HOLD_EXPIRED = "hold expired";

    private final TransferRepository transfers;
    private final AccountRepository accountRows;
    private final AccountService accounts;
    private final JournalService journal;
    private final OutboxRepository outbox;
    private final RiskService risk;
    private final Clock clock;
    private final Duration holdTtl;
    private final TransactionTemplate tx;

    // @Value injects one setting; Spring converts "15m" to a Duration.
    public TransferService(TransferRepository transfers, AccountRepository accountRows,
                           AccountService accounts, JournalService journal,
                           OutboxRepository outbox, RiskService risk, Clock clock,
                           PlatformTransactionManager txManager,
                           @Value("${ledger.transfers.hold-ttl:15m}") Duration holdTtl) {
        this.transfers = transfers;
        this.accountRows = accountRows;
        this.accounts = accounts;
        this.journal = journal;
        this.outbox = outbox;
        this.risk = risk;
        this.clock = clock;
        this.holdTtl = holdTtl;
        // The same settings @Transactional(isolation = READ_COMMITTED) gives the other methods.
        this.tx = new TransactionTemplate(txManager);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /** @param replayed true if this key had already succeeded and no money moved this time */
    public record Result(Transfer transfer, boolean replayed) {
    }

    /**
     * Starts a transfer, at most once per idempotency key, never overdrawing, and only if the risk checks
     * pass. One-step transfers complete here; with {@code hold} the money is parked in flight until
     * {@link #complete} or {@link #fail}, or until the hold expires and {@link #expireHold} gives it back.
     */
    public Result transfer(String idempotencyKey, TransferCommand cmd) {
        return transfer(null, idempotencyKey, cmd);
    }

    /**
     * As {@link #transfer(String, TransferCommand)}, with the key scoped to {@code userId}: the same key from
     * another user is a different key. Null is the internal, no-user scope.
     *
     * <p>Not {@code @Transactional}: the transaction is opened by hand with {@link TransactionTemplate}, so
     * that code can run AFTER it rolls back. A risk refusal rolls back everything (key claim included, so
     * the client may retry the key later), and only then is the refusal recorded, in a new short transaction:
     * the locks are gone and only one connection is ever in use. (Recording it in a nested REQUIRES_NEW
     * transaction while the locks are held would need a second connection per request: under load, every
     * pooled connection could end up waiting for one more, and the pool would deadlock.)
     * Call it outside any transaction; inside one, the record would be rolled back with the caller's.
     */
    public Result transfer(Long userId, String idempotencyKey, TransferCommand cmd) {
        try {
            return tx.execute(status -> start(userId, idempotencyKey, cmd));
        } catch (RiskRefusedException refused) {
            risk.recordRefusal(userId, cmd.fromAccountId(), cmd.toAccountId(), cmd.amountPaise(), idempotencyKey,
                    refused);
            throw refused;
        }
    }

    private Result start(Long userId, String idempotencyKey, TransferCommand cmd) {
        if (!transfers.claimKey(userId, idempotencyKey)) {
            Transfer original = transfers.findByKey(userId, idempotencyKey).orElseThrow();
            if (!cmd.matches(original)) {
                throw new IdempotencyConflictException("Idempotency-Key was already used for a different transfer");
            }
            return new Result(original, true);
        }

        if (cmd.fromAccountId() == cmd.toAccountId()) {
            throw new InvalidPostingException("Cannot transfer to the same account");
        }
        if (cmd.amountPaise() <= 0) {
            throw new InvalidPostingException("Amounts must be positive paise, got " + cmd.amountPaise());
        }

        // Lock first, check the balance second. The other way round is the double-spend bug.
        List<Account> locked = accountRows.lockInIdOrder(List.of(cmd.fromAccountId(), cmd.toAccountId()));
        if (locked.size() != 2) {
            throw new InvalidPostingException("Transfer references an unknown account");
        }
        if (locked.stream().anyMatch(a -> a.type() != AccountType.LIABILITY || a.code().equals(IN_FLIGHT_CODE))) {
            throw new InvalidPostingException("Transfers are only allowed between wallets (LIABILITY accounts)");
        }
        // Risk second, under the locks: what it reads (today's debits, recent transfers) can't change until we
        // commit. Before the funds check, so a frozen wallet says WALLET_FROZEN, not "insufficient funds".
        risk.check(cmd.fromAccountId(), cmd.toAccountId(), cmd.amountPaise());
        requireFunds(cmd.fromAccountId(), cmd.amountPaise());

        long destination = cmd.hold() ? inFlightId() : cmd.toAccountId();
        long txnId = move(cmd.description(), cmd.fromAccountId(), destination, cmd.amountPaise());
        // Postgres keeps microseconds and ROUNDS extra digits; truncate so the stored deadline is the real one.
        Instant expiresAt = cmd.hold() ? clock.instant().plus(holdTtl).truncatedTo(ChronoUnit.MICROS) : null;
        long id = transfers.insert(idempotencyKey, cmd, txnId, expiresAt);
        transfers.linkKey(userId, idempotencyKey, id);
        recordEvent(id, cmd, null, cmd.hold() ? TransferStatus.PENDING : TransferStatus.COMPLETED,
                "created", txnId);
        return new Result(get(id), false);
    }

    /** PENDING -> COMPLETED: held money goes to the payee. Refused once the hold has expired. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Transfer complete(long id) {
        return transition(id, TransferStatus.COMPLETED, "completed");
    }

    /** PENDING -> FAILED: held money goes back to the payer. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Transfer fail(long id, String reason) {
        return transition(id, TransferStatus.FAILED, reason);
    }

    /** COMPLETED -> REVERSED: the payee gives the money back, if they still have it. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Transfer reverse(long id, String reason) {
        return transition(id, TransferStatus.REVERSED, reason);
    }

    /**
     * PENDING -> FAILED with reason {@value #HOLD_EXPIRED}, if the hold's time is up. A new ledger
     * transaction refunds the payer; nothing is deleted. Returns false (and changes nothing) if the
     * transfer was settled meanwhile or isn't due: the caller's list may be stale, so re-check under the lock.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean expireHold(long id) {
        if (!transfers.lock(id)) {
            return false;
        }
        Transfer t = get(id);
        if (t.status() != TransferStatus.PENDING || !t.holdExpiredAt(clock.instant())) {
            return false;
        }
        transition(id, TransferStatus.FAILED, HOLD_EXPIRED);
        return true;
    }

    /** Repeating a transition that already happened is a no-op, so clients can safely retry. */
    private Transfer transition(long id, TransferStatus target, String reason) {
        if (!transfers.lock(id)) {
            throw new NotFoundException("Transfer " + id + " not found");
        }
        Transfer t = get(id);
        if (t.status() == target) {
            return t;
        }
        if (!t.status().canBecome(target)) {
            throw new IllegalTransitionException(
                    "Transfer %d is %s and cannot become %s".formatted(id, t.status(), target));
        }
        // The job may not have run yet; the deadline holds regardless.
        if (target == TransferStatus.COMPLETED && t.holdExpiredAt(clock.instant())) {
            throw new IllegalTransitionException(
                    "Transfer %d's hold expired at %s".formatted(id, t.holdExpiresAt()));
        }
        // Lock both wallets (in id order, after the transfer row) for EVERY transition, not just reversals:
        // then every event touching an account is written under that account's lock, so outbox ids follow
        // commit order per account, which is what keeps each account's published events in order.
        accountRows.lockInIdOrder(List.of(t.fromAccountId(), t.toAccountId()));
        String description = target + " transfer " + id;
        long txnId = switch (target) {
            case COMPLETED -> move(description, inFlightId(), t.toAccountId(), t.amountPaise());
            case FAILED -> move(description, inFlightId(), t.fromAccountId(), t.amountPaise());
            case REVERSED -> {
                requireFunds(t.toAccountId(), t.amountPaise());
                yield move(description, t.toAccountId(), t.fromAccountId(), t.amountPaise());
            }
            case PENDING -> throw new IllegalStateException("nothing transitions to PENDING");
        };
        TransferCommand cmd = new TransferCommand(t.fromAccountId(), t.toAccountId(), t.amountPaise(), t.description());
        recordEvent(id, cmd, t.status(), target, reason, txnId);
        return get(id);
    }

    @Transactional(readOnly = true)
    public Transfer get(long id) {
        return transfers.findById(id)
                .orElseThrow(() -> new NotFoundException("Transfer " + id + " not found"));
    }

    @Transactional(readOnly = true)
    public List<TransferEvent> events(long id) {
        get(id); // 404 if the transfer doesn't exist
        return transfers.events(id);
    }

    /** Transfers newest first, a page at a time. Null filters are not applied; see the repository. */
    @Transactional(readOnly = true)
    public Page<Transfer, Long> list(Long visibleToUser, Long accountId, TransferStatus status, Long cursor,
                                     int limit) {
        return Page.of(transfers.page(visibleToUser, accountId, status, cursor, limit + 1), limit, Transfer::id);
    }

    /** Audit event and outbox row, in the same transaction as the money. */
    private void recordEvent(long id, TransferCommand cmd, TransferStatus from, TransferStatus to, String reason,
                             long txnId) {
        long eventId = transfers.insertEvent(id, from, to, reason, txnId);
        outbox.add(eventId, new TransferChanged(id, from == null ? null : from.name(), to.name(),
                cmd.fromAccountId(), cmd.toAccountId(), cmd.amountPaise(), reason));
    }

    private long move(String description, long from, long to, long paise) {
        return journal.post(description, List.of(PostingLine.debit(from, paise), PostingLine.credit(to, paise))).id();
    }

    private void requireFunds(long accountId, long paise) {
        if (accounts.balanceOf(accountId).balancePaise() < paise) {
            throw new InsufficientFundsException("Insufficient funds in account " + accountId);
        }
    }

    // Not locked: a transfer only takes out what its own hold put in, so no balance check is needed.
    private long inFlightId() {
        return accountRows.findByCode(IN_FLIGHT_CODE).orElseThrow().id();
    }
}
