package com.zerosum.ledger.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * Creates the first admin from {@code ledger.security.bootstrap-admin.*}, if set. An
 * {@link ApplicationRunner} runs once after the application context has started (Flyway has
 * already migrated by then). There is deliberately no default password.
 */
@Component
class AdminBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AdminBootstrap.class);

    private final AuthProperties props;
    private final UserRepository users;
    private final AuthService auth;

    AdminBootstrap(AuthProperties props, UserRepository users, AuthService auth) {
        this.props = props;
        this.users = users;
        this.auth = auth;
    }

    @Override
    public void run(ApplicationArguments args) {
        AuthProperties.BootstrapAdmin admin = props.bootstrapAdmin();
        if (admin == null || isBlank(admin.username()) || isBlank(admin.password())) {
            return;
        }
        String username = AuthService.normalize(admin.username());
        if (users.findByUsername(username).isEmpty()) {
            users.insertIfAbsent(username, auth.hash(admin.password()), User.Role.ADMIN);
            log.info("Created bootstrap admin '{}'", username);
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
