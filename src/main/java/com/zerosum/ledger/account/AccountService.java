package com.zerosum.ledger.account;

import com.zerosum.ledger.common.AccountType;
import com.zerosum.ledger.common.NotFoundException;
import com.zerosum.ledger.common.Page;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

@Service
public class AccountService {

    private final AccountRepository accounts;

    public AccountService(AccountRepository accounts) {
        this.accounts = accounts;
    }

    /** A system account (cash, fees...): no owner, so only admins can use it. */
    @Transactional
    public Account open(String code, String name, AccountType type) {
        return open(code, name, type, null);
    }

    @Transactional
    public Account open(String code, String name, AccountType type, Long ownerUserId) {
        return accounts.insert(code, name, type, ownerUserId);
    }

    @Transactional(readOnly = true)
    public Account get(long id) {
        return accounts.findById(id)
                .orElseThrow(() -> new NotFoundException("Account " + id + " not found"));
    }

    @Transactional(readOnly = true)
    public Optional<Account> find(long id) {
        return accounts.findById(id);
    }

    /** Accounts newest first, a page at a time; {@code ownerUserId} null means every owner. */
    @Transactional(readOnly = true)
    public Page<AccountSummary, Long> list(Long ownerUserId, Long cursor, int limit) {
        return Page.of(accounts.page(ownerUserId, cursor, limit + 1), limit, AccountSummary::id);
    }

    /** Balance in paise, in the account's normal sense (see {@link AccountType}). */
    @Transactional(readOnly = true)
    public Balance balanceOf(long id) {
        Account account = get(id);
        long raw = accounts.sumDebitMinusCredit(id);
        return new Balance(account.id(), account.type().balanceFromDebitMinusCredit(raw), account.currency());
    }

    public record Balance(long accountId, long balancePaise, String currency) {
    }
}
