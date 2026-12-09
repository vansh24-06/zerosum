package com.zerosum.ledger.security;

import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * The authenticated user making this request. Controllers receive Spring Security's
 * {@link Authentication} as a method parameter (Spring MVC fills it in from the security context)
 * and convert it here.
 */
public record Caller(long userId, boolean admin) {

    public static Caller of(Authentication auth) {
        Jwt jwt = (Jwt) auth.getPrincipal();
        boolean admin = auth.getAuthorities().stream().anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
        return new Caller(Long.parseLong(jwt.getSubject()), admin);
    }
}
