package com.tomato.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * Creates the first admin at startup from ADMIN_EMAIL and ADMIN_PASSWORD.
 * Does nothing if they are unset or the email already exists. Never logs the password
 * and never changes an existing account.
 */
@Component
public class AdminBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AdminBootstrap.class);
    private static final int MIN_PASSWORD_LENGTH = 12;

    private final UserService users;
    private final PasswordEncoder encoder;
    private final String email;
    private final String password;

    public AdminBootstrap(UserService users, PasswordEncoder encoder,
                          @Value("${tomato.admin.email:}") String email,
                          @Value("${tomato.admin.password:}") String password) {
        this.users = users;
        this.encoder = encoder;
        this.email = email;
        this.password = password;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (email.isBlank() || password.isBlank()) {
            log.info("ADMIN_EMAIL / ADMIN_PASSWORD not set; skipping admin bootstrap");
            return;
        }
        if (password.length() < MIN_PASSWORD_LENGTH || password.length() > 72) {
            log.warn("ADMIN_PASSWORD must be 12 to 72 characters; skipping admin bootstrap");
            return;
        }
        users.findByEmail(email).ifPresentOrElse(
                existing -> {
                    if (existing.role() != Role.ADMIN) {
                        log.warn("ADMIN_EMAIL belongs to an existing {} account; not changing it", existing.role());
                    } else {
                        log.info("Admin account already exists; nothing to do");
                    }
                },
                () -> {
                    users.create(email, encoder.encode(password), Role.ADMIN);
                    log.info("Created admin account from ADMIN_EMAIL");
                });
    }
}
