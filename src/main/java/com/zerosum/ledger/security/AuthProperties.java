package com.zerosum.ledger.security;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.time.Duration;
import java.util.Base64;

/**
 * Settings under {@code ledger.security.*} in application.yaml, bound into a typed record by Spring Boot
 * ({@code @ConfigurationProperties}): no scattered {@code @Value("${...}")} strings.
 *
 * @param jwtSecret      base64 HMAC key, at least 32 bytes. Signs and verifies every token, so keep it secret.
 * @param tokenTtl       how long a login token stays valid
 * @param bootstrapAdmin optional first admin, created at startup if missing
 */
@ConfigurationProperties("ledger.security")
public record AuthProperties(String jwtSecret,
                             @DefaultValue("15m") Duration tokenTtl,
                             BootstrapAdmin bootstrapAdmin) {

    public record BootstrapAdmin(String username, String password) {
    }

    /** Fails startup, rather than running with a missing or guessable key. */
    SecretKey signingKey() {
        if (jwtSecret == null || jwtSecret.isBlank()) {
            throw new IllegalStateException(
                    "ledger.security.jwt-secret is not set: export LEDGER_JWT_SECRET (base64, 32+ bytes)");
        }
        byte[] bytes = Base64.getDecoder().decode(jwtSecret.strip());
        if (bytes.length < 32) {
            throw new IllegalStateException("ledger.security.jwt-secret must decode to at least 32 bytes for HS256");
        }
        return new SecretKeySpec(bytes, "HmacSHA256");
    }
}
