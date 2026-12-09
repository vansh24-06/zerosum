package com.zerosum.ledger.security;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public class UserRepository {

    private static final RowMapper<User> ROW_MAPPER = (rs, n) -> new User(
            rs.getLong("id"), rs.getString("username"), rs.getString("password_hash"),
            User.Role.valueOf(rs.getString("role")));

    private final JdbcClient jdbc;

    public UserRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Throws DuplicateKeyException (→ 409) if the username is taken. */
    public User insert(String username, String passwordHash, User.Role role) {
        return jdbc.sql("""
                        INSERT INTO users (username, password_hash, role) VALUES (:username, :hash, :role)
                        RETURNING id, username, password_hash, role
                        """)
                .param("username", username)
                .param("hash", passwordHash)
                .param("role", role.name())
                .query(ROW_MAPPER)
                .single();
    }

    /** For the startup admin: safe if several instances start at once. */
    public void insertIfAbsent(String username, String passwordHash, User.Role role) {
        jdbc.sql("""
                        INSERT INTO users (username, password_hash, role) VALUES (:username, :hash, :role)
                        ON CONFLICT (username) DO NOTHING
                        """)
                .param("username", username)
                .param("hash", passwordHash)
                .param("role", role.name())
                .update();
    }

    public Optional<User> findByUsername(String username) {
        return jdbc.sql("SELECT id, username, password_hash, role FROM users WHERE username = :username")
                .param("username", username)
                .query(ROW_MAPPER)
                .optional();
    }

    public boolean existsById(long id) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM users WHERE id = :id)").param("id", id)
                .query(Boolean.class).single();
    }
}
