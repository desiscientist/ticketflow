package com.ticketflow.gateway.auth;

import com.ticketflow.gateway.config.SecurityConfig;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;

import javax.crypto.SecretKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtServiceTest {

    private final SecurityConfig config = new SecurityConfig();
    private final SecretKey key = config.jwtSigningKey("test-secret-that-is-at-least-32-bytes-long!!");
    private final ReactiveJwtDecoder decoder = config.jwtDecoder(key);

    private JwtService serviceAt(Instant now) {
        return new JwtService(config.jwtEncoder(key), Clock.fixed(now, ZoneOffset.UTC), Duration.ofHours(1));
    }

    @Test
    void issuedTokenRoundTripsWithSubjectRolesAndIssuer() {
        String token = serviceAt(Instant.now()).issue("alice", List.of("USER", "ADMIN")).accessToken();

        Jwt jwt = decoder.decode(token).block();

        assertThat(jwt.getSubject()).isEqualTo("alice");
        assertThat(jwt.getClaimAsStringList("roles")).containsExactly("USER", "ADMIN");
        assertThat(jwt.getClaimAsString("iss")).isEqualTo("ticketflow");
    }

    @Test
    void tamperedTokenIsRejected() {
        String token = serviceAt(Instant.now()).issue("alice", List.of("USER")).accessToken();
        String[] parts = token.split("\\.");
        // Swap in a payload claiming ADMIN; the signature no longer matches.
        String forgedPayload = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
                "{\"iss\":\"ticketflow\",\"sub\":\"alice\",\"roles\":[\"ADMIN\"],\"exp\":4102444800}".getBytes());
        String forged = parts[0] + "." + forgedPayload + "." + parts[2];

        assertThatThrownBy(() -> decoder.decode(forged).block())
                .isInstanceOf(BadJwtException.class)
                .rootCause().hasMessageContaining("Invalid signature");
    }

    @Test
    void expiredTokenIsRejected() {
        String token = serviceAt(Instant.now().minus(Duration.ofHours(3))).issue("alice", List.of("USER")).accessToken();

        assertThatThrownBy(() -> decoder.decode(token).block()).hasMessageContaining("expired");
    }

    @Test
    void shortSecretIsRefusedAtStartup() {
        assertThatThrownBy(() -> config.jwtSigningKey("too-short")).isInstanceOf(IllegalStateException.class);
    }
}
