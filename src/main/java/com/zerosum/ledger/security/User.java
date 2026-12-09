package com.zerosum.ledger.security;

/** A login identity. {@code passwordHash} never leaves the server: it is not part of any response. */
public record User(long id, String username, String passwordHash, Role role) {

    public enum Role { USER, ADMIN }
}
