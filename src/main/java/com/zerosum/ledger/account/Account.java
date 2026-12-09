package com.zerosum.ledger.account;

import com.zerosum.ledger.common.AccountType;

import java.time.OffsetDateTime;

/**
 * A Java {@code record} is an immutable data carrier: the compiler generates the
 * constructor, getters ({@code id()}, {@code code()}...), equals/hashCode and toString.
 * Note there is NO balance field: balance is always derived from entries.
 *
 * @param ownerUserId the user who may spend from this account; null for system accounts
 */
public record Account(long id, String code, String name, AccountType type, String currency,
                      Long ownerUserId, OffsetDateTime createdAt) {
}
