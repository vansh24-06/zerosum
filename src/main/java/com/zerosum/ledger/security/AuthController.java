package com.zerosum.ledger.security;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** The only endpoints that work without a token (see {@link SecurityConfig}). */
@RestController
@RequestMapping("/auth")
public class AuthController {

    private final AuthService auth;

    public AuthController(AuthService auth) {
        this.auth = auth;
    }

    public record RegisterRequest(@NotBlank @Pattern(regexp = "[A-Za-z0-9_.-]{3,50}") String username,
                                  @NotBlank @Size(min = 8, max = 72) String password) {
    }

    public record LoginRequest(@NotBlank String username, @NotBlank String password) {
    }

    public record UserResponse(long id, String username, User.Role role) {
    }

    /** Anyone can sign up, always as a plain USER. Admins come from configuration. */
    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public UserResponse register(@Valid @RequestBody RegisterRequest req) {
        User u = auth.register(req.username(), req.password());
        return new UserResponse(u.id(), u.username(), u.role());
    }

    @PostMapping("/login")
    public TokenService.Token login(@Valid @RequestBody LoginRequest req) {
        return auth.login(req.username(), req.password());
    }
}
