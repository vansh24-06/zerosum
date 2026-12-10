package com.zerosum.ledger.security;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Who may call what. Spring Security runs a chain of servlet filters BEFORE any controller:
 * the bearer-token filter reads {@code Authorization: Bearer <jwt>}, checks its signature, expiry
 * and issuer with {@link JwtDecoder}, and turns its {@code roles} claim into authorities
 * ({@code ROLE_USER}, {@code ROLE_ADMIN}). Then the rules below decide:
 * no or bad token → 401 Unauthorized; valid token without the needed role → 403 Forbidden.
 *
 * <p>Ownership ("only from your own accounts") depends on data, not on the URL, so it is checked
 * in the controllers by {@link AccessGuard}.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AuthProperties.class)
public class SecurityConfig {

    @Bean
    SecurityFilterChain api(HttpSecurity http) throws Exception {
        http
                // CSRF protects cookie-based sessions; a bearer token is never sent automatically by a browser.
                .csrf(csrf -> csrf.disable())
                // No HTTP session: every request must carry its token.
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.POST, "/auth/register", "/auth/login").permitAll()
                        .requestMatchers("/actuator/health", "/actuator/health/**", "/error").permitAll()
                        // Trusted operations: raw postings skip the overdraft check; settlement is the bank's job.
                        .requestMatchers("/ledger-transactions/**", "/reconciliations/**").hasRole("ADMIN")
                        // Risk administration: kill switches and the record of refused transfers.
                        .requestMatchers("/admin/**").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.POST, "/transfers/*/complete", "/transfers/*/fail",
                                "/transfers/*/reverse").hasRole("ADMIN")
                        .anyRequest().authenticated())
                .oauth2ResourceServer(rs -> rs.jwt(jwt -> jwt.jwtAuthenticationConverter(rolesFromClaim())));
        return http.build();
    }

    /** BCrypt: slow on purpose and salted per password, so a stolen table is expensive to crack. */
    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    JwtDecoder jwtDecoder(AuthProperties props) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(props.signingKey())
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
        // Checks exp/nbf (with 60s clock skew) and that we issued the token.
        decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(TokenService.ISSUER));
        return decoder;
    }

    @Bean
    JwtEncoder jwtEncoder(AuthProperties props) {
        return NimbusJwtEncoder.withSecretKey(props.signingKey()).build();
    }

    private static JwtAuthenticationConverter rolesFromClaim() {
        JwtGrantedAuthoritiesConverter roles = new JwtGrantedAuthoritiesConverter();
        roles.setAuthoritiesClaimName(TokenService.ROLES_CLAIM);
        roles.setAuthorityPrefix("ROLE_");
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(roles);
        return converter;
    }
}
