package com.zerosum.ledger.security;

import com.zerosum.ledger.common.BadRequestException;
import com.zerosum.ledger.common.InvalidCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

@Service
public class AuthService {

    private final UserRepository users;
    private final PasswordEncoder encoder;
    private final TokenService tokens;
    /** Checked when the username doesn't exist, so a wrong username takes as long as a wrong password. */
    private final String dummyHash;

    public AuthService(UserRepository users, PasswordEncoder encoder, TokenService tokens) {
        this.users = users;
        this.encoder = encoder;
        this.tokens = tokens;
        this.dummyHash = encoder.encode("not-a-real-password");
    }

    @Transactional
    public User register(String username, String password) {
        return users.insert(normalize(username), hash(password), User.Role.USER);
    }

    /** Same error for an unknown user and a wrong password: don't tell an attacker which usernames exist. */
    @Transactional(readOnly = true)
    public TokenService.Token login(String username, String password) {
        User user = users.findByUsername(normalize(username)).orElse(null);
        boolean ok = encoder.matches(password, user == null ? dummyHash : user.passwordHash());
        if (user == null || !ok) {
            throw new InvalidCredentialsException("Invalid username or password");
        }
        return tokens.issue(user);
    }

    String hash(String password) {
        // BCrypt only looks at the first 72 bytes; refuse longer passwords rather than silently truncating.
        if (password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new BadRequestException("Password must be at most 72 bytes");
        }
        return encoder.encode(password);
    }

    static String normalize(String username) {
        return username.strip().toLowerCase(Locale.ROOT);
    }
}
