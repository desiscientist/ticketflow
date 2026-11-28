package com.ticketflow.event.cache;

import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.Cache;
import org.springframework.cache.support.SimpleValueWrapper;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentMap;

/**
 * L1 = a small in-process Caffeine cache (TTL of about a second), L2 = Redis (shared by all instances).
 *
 * <p>Why: a load test showed that when Redis became slow, every cache read fell through to
 * Postgres at the same time (~300 availability queries/s), the 20-connection pool ran dry
 * and requests failed. With L1 in front:
 * <ul>
 *   <li><b>Single flight</b>: concurrent misses for one key share ONE load. The first caller
 *       installs a CompletableFuture; everyone else waits on it. So with Redis down, Postgres
 *       sees at most one query per key per instance per L1 TTL, not one per request.</li>
 *   <li>Waiting on a future parks a virtual thread cleanly. Caffeine's own get(key, loader)
 *       would hold a synchronized lock during the load, which pins virtual-thread carriers
 *       on Java 21.</li>
 *   <li>Redis errors are treated as misses, and {@link RemoteCacheGuard} skips Redis for a few
 *       seconds after a failure.</li>
 * </ul>
 * Trade-off: an eviction only clears L1 on THIS instance; other instances may serve their
 * L1 copy until it expires (about 1 s for seat data). The booking path is authoritative, so a
 * slightly stale seat map is acceptable.
 */
public class TwoLevelCache implements Cache {

    private static final Logger log = LoggerFactory.getLogger(TwoLevelCache.class);

    private final String name;
    private final ConcurrentMap<Object, CompletableFuture<Object>> local;
    private final Cache remote;
    private final RemoteCacheGuard guard;
    private final Counter localHits;
    private final Counter remoteHits;
    private final Counter misses;
    private final MeterRegistry registry;

    public TwoLevelCache(String name, Cache remote, Duration localTtl, long localMaxSize,
                         RemoteCacheGuard guard, MeterRegistry registry) {
        this.name = name;
        this.remote = remote;
        this.guard = guard;
        this.registry = registry;
        this.local = Caffeine.newBuilder()
                .expireAfterWrite(localTtl)
                .maximumSize(localMaxSize)
                .<Object, CompletableFuture<Object>>build()
                .asMap();
        // Same metric name Spring Boot uses for caches, so dashboards and the k6 script keep working.
        this.localHits = gets("hit", "local");
        this.remoteHits = gets("hit", "redis");
        this.misses = gets("miss", "none");
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public Object getNativeCache() {
        return this;
    }

    @Override
    public ValueWrapper get(Object key) {
        Object value = localValue(key);
        if (value != null) {
            localHits.increment();
            return new SimpleValueWrapper(value);
        }
        ValueWrapper fromRemote = remoteGet(key);
        if (fromRemote != null && fromRemote.get() != null) {
            remoteHits.increment();
            local.put(key, CompletableFuture.completedFuture(fromRemote.get()));
            return fromRemote;
        }
        misses.increment();
        return null;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T get(Object key, Class<T> type) {
        ValueWrapper wrapper = get(key);
        if (wrapper == null) {
            return null;
        }
        Object value = wrapper.get();
        if (type != null && value != null && !type.isInstance(value)) {
            throw new IllegalStateException("Cached value is not of required type " + type.getName());
        }
        return (T) value;
    }

    /** The path @Cacheable(sync = true) uses: single-flight load across L1, L2 and the loader. */
    @Override
    @SuppressWarnings("unchecked")
    public <T> T get(Object key, Callable<T> valueLoader) {
        CompletableFuture<Object> mine = new CompletableFuture<>();
        CompletableFuture<Object> existing = local.putIfAbsent(key, mine);
        if (existing != null) {
            try {
                Object value = existing.join(); // someone else is loading (or has loaded) it: wait
                localHits.increment();
                return (T) value;
            } catch (CompletionException e) {
                throw unwrap(key, valueLoader, e);
            }
        }
        try {
            Object value;
            ValueWrapper fromRemote = remoteGet(key);
            if (fromRemote != null && fromRemote.get() != null) {
                remoteHits.increment();
                value = fromRemote.get();
            } else {
                misses.increment();
                value = valueLoader.call(); // the only caller that reaches the database
                if (value != null) {
                    remotePut(key, value);
                }
            }
            mine.complete(value);
            if (value == null) {
                local.remove(key, mine); // never cache nulls
            }
            return (T) value;
        } catch (Throwable t) {
            local.remove(key, mine);
            mine.completeExceptionally(t);
            throw t instanceof RuntimeException re ? re : new ValueRetrievalException(key, valueLoader, t);
        }
    }

    @Override
    public void put(Object key, Object value) {
        if (value == null) {
            evict(key);
            return;
        }
        local.put(key, CompletableFuture.completedFuture(value));
        remotePut(key, value);
    }

    @Override
    public void evict(Object key) {
        local.remove(key);
        if (guard.allowRemote()) {
            try {
                remote.evict(key);
            } catch (RuntimeException e) {
                // Redis keeps the old entry until its (short) TTL: staleness is bounded.
                failed("evict", e);
            }
        }
    }

    @Override
    public void clear() {
        local.clear();
        if (guard.allowRemote()) {
            try {
                remote.clear();
            } catch (RuntimeException e) {
                failed("clear", e);
            }
        }
    }

    private Object localValue(Object key) {
        CompletableFuture<Object> future = local.get(key);
        if (future == null || !future.isDone() || future.isCompletedExceptionally()) {
            return null;
        }
        return future.getNow(null);
    }

    private ValueWrapper remoteGet(Object key) {
        if (!guard.allowRemote()) {
            return null;
        }
        try {
            return remote.get(key);
        } catch (RuntimeException e) {
            failed("get", e);
            return null;
        }
    }

    private void remotePut(Object key, Object value) {
        if (!guard.allowRemote()) {
            return;
        }
        try {
            remote.put(key, value);
        } catch (RuntimeException e) {
            failed("put", e);
        }
    }

    private void failed(String operation, RuntimeException e) {
        boolean wasClosed = guard.allowRemote();
        guard.recordFailure();
        if (wasClosed) {
            log.warn("Redis cache {} failed on '{}'; using local cache + database for a few seconds: {}",
                    operation, name, e.toString());
        }
        Counter.builder("ticketflow.cache.errors").tag("cache", name).tag("operation", operation)
                .register(registry).increment();
    }

    private RuntimeException unwrap(Object key, Callable<?> loader, CompletionException e) {
        Throwable cause = e.getCause() == null ? e : e.getCause();
        return cause instanceof RuntimeException re ? re : new ValueRetrievalException(key, loader, cause);
    }

    private Counter gets(String result, String tier) {
        return Counter.builder("cache.gets")
                .description("Cache lookups by result and by the tier that answered")
                .tag("name", name)
                .tag("result", result)
                .tag("tier", tier)
                .register(registry);
    }
}
