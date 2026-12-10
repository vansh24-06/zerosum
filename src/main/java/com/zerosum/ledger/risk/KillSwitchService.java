package com.zerosum.ledger.risk;

import com.zerosum.ledger.account.Account;
import com.zerosum.ledger.account.AccountRepository;
import com.zerosum.ledger.common.AccountType;
import com.zerosum.ledger.common.InvalidPostingException;
import com.zerosum.ledger.common.NotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * Kill switches, flipped by admins: freeze one wallet (nothing may leave it; money may still come in), or
 * pause every transfer. Each change is a new event row with the admin and the reason; asking for the state
 * a switch is already in changes nothing and records nothing.
 */
@Service
public class KillSwitchService {

    /** A switch after a request: its state, whether this request changed it, and the latest change (if any). */
    public record SwitchState(Long accountId, boolean on, boolean changed, SwitchEvent lastChange) {
    }

    /** Everything an admin needs to see: is everything paused, and which wallets are frozen. */
    public record Status(SwitchState transfers, List<SwitchEvent> frozenWallets) {
    }

    private final KillSwitchRepository switches;
    private final AccountRepository accountRows;
    private final Clock clock;

    public KillSwitchService(KillSwitchRepository switches, AccountRepository accountRows, Clock clock) {
        this.switches = switches;
        this.accountRows = accountRows;
        this.clock = clock;
    }

    /**
     * Freezes or unfreezes a wallet. Takes the wallet's row lock first, the SAME lock every transfer from it
     * takes: a transfer already holding it finishes first, and every transfer after this commits sees the
     * new state. So the switch takes effect at one exact point, with no transfer slipping through after it.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public SwitchState setFrozen(long adminUserId, long accountId, boolean frozen, String reason) {
        List<Account> locked = accountRows.lockInIdOrder(List.of(accountId));
        if (locked.isEmpty()) {
            throw new NotFoundException("Account " + accountId + " not found");
        }
        if (locked.getFirst().type() != AccountType.LIABILITY) {
            throw new InvalidPostingException("Only wallets (LIABILITY accounts) can be frozen");
        }
        // A separate statement after the lock: it sees every change committed while we waited.
        var latest = switches.latestFreeze(accountId);
        if (latest.map(SwitchEvent::on).orElse(false) == frozen) {
            return new SwitchState(accountId, frozen, false, latest.orElse(null));
        }
        SwitchEvent event = switches.insertFreeze(accountId, frozen, adminUserId, reason, now());
        return new SwitchState(accountId, frozen, true, event);
    }

    /**
     * Pauses or resumes all transfers. Transfers read this switch without a lock (locking one row on every
     * transfer would make it the busiest row in the database), so a transfer already past its check when the
     * pause commits still completes. Every transfer that checks after it is refused.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public SwitchState setPaused(long adminUserId, boolean paused, String reason) {
        switches.lockPauseSwitch();
        var latest = switches.latestPause();
        if (latest.map(SwitchEvent::on).orElse(false) == paused) {
            return new SwitchState(null, paused, false, latest.orElse(null));
        }
        return new SwitchState(null, paused, true, switches.insertPause(paused, adminUserId, reason, now()));
    }

    @Transactional(readOnly = true)
    public Status status() {
        var latest = switches.latestPause();
        return new Status(new SwitchState(null, latest.map(SwitchEvent::on).orElse(false), false,
                latest.orElse(null)), switches.frozenWallets());
    }

    private java.time.Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
