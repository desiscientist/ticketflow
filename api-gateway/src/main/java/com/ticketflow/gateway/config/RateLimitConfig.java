package com.ticketflow.gateway.config;

import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.util.Optional;

/**
 * Rate limits are per USER, not per IP: thousands of fans behind one mobile carrier NAT
 * share an IP, and a bot can rotate IPs. Anonymous requests fall back to the client IP.
 *
 * <p>The limiter itself is Spring Cloud Gateway's RedisRateLimiter: a token bucket kept in
 * Redis and updated by a Lua script, so all gateway instances share one budget per user.
 * If Redis is down it FAILS OPEN (lets requests through): losing rate limiting for a while
 * is better than rejecting every request.
 */
@Configuration
public class RateLimitConfig {

    @Bean
    public KeyResolver userKeyResolver() {
        return exchange -> exchange.getPrincipal()
                .map(principal -> "user:" + principal.getName())
                .switchIfEmpty(Mono.fromSupplier(() -> "ip:" + Optional.ofNullable(exchange.getRequest().getRemoteAddress())
                        .map(InetSocketAddress::getHostString)
                        .orElse("unknown")));
    }
}
