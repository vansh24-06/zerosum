package com.zerosum.ledger.security;

import com.zerosum.ledger.account.Account;
import com.zerosum.ledger.account.AccountService;
import com.zerosum.ledger.common.AccountType;
import com.zerosum.ledger.common.ForbiddenException;
import com.zerosum.ledger.common.InvalidPostingException;
import com.zerosum.ledger.transfer.Transfer;
import org.springframework.stereotype.Component;

import java.util.Objects;

/**
 * Data-dependent permission checks ("is this YOUR account?"), used by the controllers. Services stay
 * free of HTTP and security concerns, so tests and jobs can call them directly.
 * Owners never change (a trigger in V6 refuses), so checking before the service's transaction is safe.
 */
@Component
public class AccessGuard {

    private final AccountService accounts;
    private final UserRepository users;

    public AccessGuard(AccountService accounts, UserRepository users) {
        this.accounts = accounts;
        this.users = users;
    }

    /**
     * Who will own a new account. Users may only open wallets for themselves; admins may open any
     * account, for any user or for nobody (system accounts).
     */
    public Long ownerForNewAccount(Caller caller, AccountType type, Long requestedOwner) {
        if (caller.admin()) {
            if (requestedOwner != null && !users.existsById(requestedOwner)) {
                throw new InvalidPostingException("User " + requestedOwner + " does not exist");
            }
            return requestedOwner;
        }
        if (type != AccountType.LIABILITY) {
            throw new ForbiddenException("Only admins can open " + type + " accounts");
        }
        if (requestedOwner != null && requestedOwner != caller.userId()) {
            throw new ForbiddenException("You can only open accounts for yourself");
        }
        return caller.userId();
    }

    /**
     * Whose accounts a list shows. Users: their own (asking for anyone else's is 403). Admins: the owner
     * they name, or every account (null) if they name none.
     */
    public Long ownerFilterForList(Caller caller, Long requestedOwner) {
        if (caller.admin()) {
            return requestedOwner;
        }
        if (requestedOwner != null && requestedOwner != caller.userId()) {
            throw new ForbiddenException("You can only list your own accounts");
        }
        return caller.userId();
    }

    /** Spending: only the owner, admins included. Admins move money with /ledger-transactions instead. */
    public void requireCanSpendFrom(Caller caller, long accountId) {
        Long owner = accounts.find(accountId).map(Account::ownerUserId).orElse(null);
        if (!Objects.equals(owner, caller.userId())) {
            throw new ForbiddenException("You can only move money from your own accounts");
        }
    }

    /** Reading an account: its owner or an admin. 404 if it doesn't exist. */
    public void requireCanRead(Caller caller, long accountId) {
        Account account = accounts.get(accountId);
        if (!caller.admin() && !Objects.equals(account.ownerUserId(), caller.userId())) {
            throw new ForbiddenException("Not your account");
        }
    }

    /** Reading a transfer: the payer's or payee's owner, or an admin. */
    public void requireCanRead(Caller caller, Transfer t) {
        if (caller.admin() || ownedBy(t.fromAccountId(), caller) || ownedBy(t.toAccountId(), caller)) {
            return;
        }
        throw new ForbiddenException("Not your transfer");
    }

    private boolean ownedBy(long accountId, Caller caller) {
        return accounts.find(accountId).map(a -> Objects.equals(a.ownerUserId(), caller.userId())).orElse(false);
    }
}
