package com.zerosum.ledger.security;

import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;

/**
 * Issues signed JWTs. A JWT is three base64 parts, header.claims.signature: anyone can READ the claims,
 * but only a holder of the secret can produce a valid signature, so the server can trust
 * "sub=42, roles=[USER]" without a database lookup on every request. The price: a token can't be
 * revoked before it expires, which is why the lifetime is short.
 */
@Service
public class TokenService {

    static final String ISSUER = "zerosum";
    static final String ROLES_CLAIM = "roles";

    private final JwtEncoder encoder;
    private final AuthProperties props;

    public TokenService(JwtEncoder encoder, AuthProperties props) {
        this.encoder = encoder;
        this.props = props;
    }

    public record Token(String accessToken, String tokenType, long expiresIn) {
    }

    public Token issue(User user) {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(ISSUER)
                .subject(Long.toString(user.id()))   // Caller reads the user id from here
                .claim("username", user.username())
                .claim(ROLES_CLAIM, List.of(user.role().name()))
                .issuedAt(now)
                .expiresAt(now.plus(props.tokenTtl()))
                .build();
        String jwt = encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
        return new Token(jwt, "Bearer", props.tokenTtl().toSeconds());
    }
}
