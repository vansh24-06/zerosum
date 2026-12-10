package com.zerosum.ledger.account;

import com.zerosum.ledger.common.AccountType;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * Data access with Spring's {@link JdbcClient}: we write the SQL ourselves and map rows
 * to records. Spring injects the JdbcClient through the constructor (constructor injection:
 * no {@code @Autowired} needed when there is a single constructor).
 */
@Repository
public class AccountRepository {

    private static final RowMapper<Account> ROW_MAPPER = (rs, rowNum) -> new Account(
            rs.getLong("id"),
            rs.getString("code"),
            rs.getString("name"),
            AccountType.valueOf(rs.getString("type")),
            rs.getString("currency"),
            rs.getObject("owner_user_id", Long.class),
            rs.getObject("created_at", OffsetDateTime.class));

    private final JdbcClient jdbc;

    public AccountRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Account insert(String code, String name, AccountType type, Long ownerUserId) {
        return jdbc.sql("""
                        INSERT INTO accounts (code, name, type, owner_user_id)
                        VALUES (:code, :name, :type, :owner)
                        RETURNING id, code, name, type, currency, owner_user_id, created_at
                        """)
                .param("code", code)
                .param("name", name)
                .param("type", type.name())
                .param("owner", ownerUserId)
                .query(ROW_MAPPER)
                .single();
    }

    public Optional<Account> findById(long id) {
        return jdbc.sql("SELECT id, code, name, type, currency, owner_user_id, created_at FROM accounts WHERE id = :id")
                .param("id", id)
                .query(ROW_MAPPER)
                .optional();
    }

    public Optional<Account> findByCode(String code) {
        return jdbc.sql("SELECT id, code, name, type, currency, owner_user_id, created_at FROM accounts WHERE code = :code")
                .param("code", code)
                .query(ROW_MAPPER)
                .optional();
    }

    /**
     * Locks the account rows until the current transaction ends. ORDER BY id means everyone
     * locks in the same order, so two opposite transfers (A->B and B->A) cannot deadlock.
     */
    public List<Account> lockInIdOrder(Collection<Long> ids) {
        return jdbc.sql("""
                        SELECT id, code, name, type, currency, owner_user_id, created_at
                          FROM accounts
                         WHERE id IN (:ids)
                         ORDER BY id
                           FOR UPDATE
                        """)
                .param("ids", ids)
                .query(ROW_MAPPER)
                .list();
    }

    /**
     * Keyset page, newest first: up to {@code limit} accounts with id below {@code beforeId} (all, if null),
     * owned by {@code ownerUserId} (any owner, system accounts included, if null). Each row carries its raw
     * debit-minus-credit sum, computed from the entries like {@link #sumDebitMinusCredit}.
     */
    public List<AccountSummary> page(Long ownerUserId, Long beforeId, int limit) {
        var query = jdbc.sql("""
                        SELECT a.id, a.code, a.name, a.type, a.currency, a.owner_user_id, a.created_at,
                               (SELECT COALESCE(SUM(CASE e.direction WHEN 'DEBIT' THEN e.amount_paise
                                                                     ELSE -e.amount_paise END), 0)
                                  FROM ledger_entries e
                                 WHERE e.account_id = a.id) AS debit_minus_credit
                          FROM accounts a
                         WHERE a.id < :before %s
                         ORDER BY a.id DESC
                         LIMIT :limit
                        """.formatted(ownerUserId == null ? "" : "AND a.owner_user_id = :owner"))
                .param("before", beforeId == null ? Long.MAX_VALUE : beforeId)
                .param("limit", limit);
        if (ownerUserId != null) {
            query = query.param("owner", ownerUserId);
        }
        return query.query((rs, n) -> {
            AccountType type = AccountType.valueOf(rs.getString("type"));
            return new AccountSummary(rs.getLong("id"), rs.getString("code"), rs.getString("name"), type,
                    rs.getString("currency"), rs.getObject("owner_user_id", Long.class),
                    rs.getObject("created_at", OffsetDateTime.class),
                    type.balanceFromDebitMinusCredit(rs.getLong("debit_minus_credit")));
        }).list();
    }

    /**
     * Raw "sum of debits minus sum of credits" for one account, computed by Postgres.
     * This is the heart of rule "balance = sum of entries": nothing is cached.
     */
    public long sumDebitMinusCredit(long accountId) {
        return jdbc.sql("""
                        SELECT COALESCE(SUM(CASE direction WHEN 'DEBIT' THEN amount_paise
                                                           ELSE -amount_paise END), 0)
                          FROM ledger_entries
                         WHERE account_id = :accountId
                        """)
                .param("accountId", accountId)
                .query(Long.class)
                .single();
    }
}
