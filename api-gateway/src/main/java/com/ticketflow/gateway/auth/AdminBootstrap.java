package com.ticketflow.gateway.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/** Creates the admin account (from env vars) on startup if it does not exist yet. */
@Component
public class AdminBootstrap {

    private static final Logger log = LoggerFactory.getLogger(AdminBootstrap.class);

    private final UserStore userStore;
    private final PasswordEncoder passwordEncoder;
    private final String username;
    private final String password;

    public AdminBootstrap(UserStore userStore, PasswordEncoder passwordEncoder,
                          @Value("${ticketflow.auth.admin.username:admin}") String username,
                          @Value("${ticketflow.auth.admin.password:}") String password) {
        this.userStore = userStore;
        this.passwordEncoder = passwordEncoder;
        this.username = username;
        this.password = password;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void createAdmin() {
        if (password.isBlank()) {
            log.info("ADMIN_PASSWORD not set; no admin account created");
            return;
        }
        try {
            Boolean created = userStore.createIfAbsent(username, passwordEncoder.encode(password), List.of("USER", "ADMIN"))
                    .block(Duration.ofSeconds(5));
            log.info("Admin account '{}' {}", username, Boolean.TRUE.equals(created) ? "created" : "already exists");
        } catch (RuntimeException e) {
            log.warn("Could not create admin account (Redis down?): {}", e.toString());
        }
    }
}
