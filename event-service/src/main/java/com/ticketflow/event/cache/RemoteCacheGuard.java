package com.ticketflow.event.cache;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A tiny circuit breaker for Redis. After a Redis error we skip Redis entirely for a cool-down
 * period, so a slow or dead Redis costs one timeout every few seconds instead of a 500 ms
 * timeout on every single request.
 */
public class RemoteCacheGuard {

    private final long cooldownNanos;
    // Start at "now", not Long.MIN_VALUE: nanoTime() - MIN_VALUE overflows to a negative number,
    // which would make the guard look permanently open (Redis never used). Compare nanoTime
    // values only by subtraction, as the JDK docs require.
    private final AtomicLong skipUntil = new AtomicLong(System.nanoTime());

    public RemoteCacheGuard(Duration cooldown) {
        this.cooldownNanos = cooldown.toNanos();
    }

    public boolean allowRemote() {
        return System.nanoTime() - skipUntil.get() >= 0;
    }

    public void recordFailure() {
        skipUntil.set(System.nanoTime() + cooldownNanos);
    }

    public boolean isOpen() {
        return !allowRemote();
    }
}
