package com.ticketflow.event.cache;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;

import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Wraps every Redis cache in a {@link TwoLevelCache} with its own local TTL. */
public class TwoLevelCacheManager implements CacheManager {

    private final CacheManager remote;
    private final Map<String, Duration> localTtls;
    private final Duration defaultLocalTtl;
    private final RemoteCacheGuard guard;
    private final MeterRegistry registry;
    private final Map<String, TwoLevelCache> caches = new ConcurrentHashMap<>();

    public TwoLevelCacheManager(CacheManager remote, Map<String, Duration> localTtls, Duration defaultLocalTtl,
                                RemoteCacheGuard guard, MeterRegistry registry) {
        this.remote = remote;
        this.localTtls = localTtls;
        this.defaultLocalTtl = defaultLocalTtl;
        this.guard = guard;
        this.registry = registry;
    }

    @Override
    public Cache getCache(String name) {
        return caches.computeIfAbsent(name, n -> {
            Cache redis = remote.getCache(n);
            if (redis == null) {
                throw new IllegalStateException("No Redis cache named " + n);
            }
            return new TwoLevelCache(n, redis, localTtls.getOrDefault(n, defaultLocalTtl), 10_000, guard, registry);
        });
    }

    @Override
    public Collection<String> getCacheNames() {
        return remote.getCacheNames();
    }
}
