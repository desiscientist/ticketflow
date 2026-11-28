package com.ticketflow.gateway.auth;

import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Demo user store: one Redis hash per user ({@code user:<name>} -> password hash, roles).
 * Good enough to drive JWT login and load tests. In production this lives in a dedicated
 * identity service or provider (Keycloak, Auth0, Cognito) and the gateway only validates tokens.
 */
@Component
public class UserStore {

    private final ReactiveStringRedisTemplate redis;

    public UserStore(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
    }

    /** Creates the user only if the name is free (HSETNX on the password field = atomic "insert if absent"). */
    public Mono<Boolean> createIfAbsent(String username, String passwordHash, List<String> roles) {
        String key = key(username);
        return redis.opsForHash().putIfAbsent(key, "password", passwordHash)
                .flatMap(created -> created
                        ? redis.opsForHash().put(key, "roles", String.join(",", roles)).thenReturn(true)
                        : Mono.just(false));
    }

    public Mono<StoredUser> find(String username) {
        return redis.opsForHash().entries(key(username))
                .collectMap(e -> (String) e.getKey(), e -> (String) e.getValue())
                .filter(map -> map.containsKey("password"))
                .map(map -> toUser(username, map));
    }

    private static StoredUser toUser(String username, Map<String, String> map) {
        String roles = map.getOrDefault("roles", "USER");
        return new StoredUser(username, map.get("password"), Arrays.asList(roles.split(",")));
    }

    private static String key(String username) {
        return "user:" + username.toLowerCase();
    }

    public record StoredUser(String username, String passwordHash, List<String> roles) {
    }
}
