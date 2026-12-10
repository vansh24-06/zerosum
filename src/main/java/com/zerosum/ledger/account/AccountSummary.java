package com.zerosum.ledger.account;

import com.zerosum.ledger.common.AccountType;

import java.time.OffsetDateTime;

/**
 * An account as listed by {@code GET /accounts}: the {@link Account} fields plus its balance, derived from
 * its entries at read time (in the account's normal sense, like {@code /balance}). Nothing is stored.
 */
public record AccountSummary(long id, String code, String name, AccountType type, String currency,
                             Long ownerUserId, OffsetDateTime createdAt, long balancePaise) {
}
