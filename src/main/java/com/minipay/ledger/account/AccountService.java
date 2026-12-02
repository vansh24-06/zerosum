package com.minipay.ledger.account;

import com.minipay.ledger.common.AccountType;
import com.minipay.ledger.common.NotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AccountService {

    private final AccountRepository accounts;

    public AccountService(AccountRepository accounts) {
        this.accounts = accounts;
    }

    @Transactional
    public Account open(String code, String name, AccountType type) {
        return accounts.insert(code, name, type);
    }

    @Transactional(readOnly = true)
    public Account get(long id) {
        return accounts.findById(id)
                .orElseThrow(() -> new NotFoundException("Account " + id + " not found"));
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
