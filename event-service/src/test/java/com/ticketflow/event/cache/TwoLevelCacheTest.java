package com.ticketflow.event.cache;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.concurrent.ConcurrentMapCache;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TwoLevelCacheTest {

    /** A Redis stand-in that can be "taken down" and counts how often it is called. */
    static class FlakyRemote extends ConcurrentMapCache {
        final AtomicBoolean down = new AtomicBoolean();
        final AtomicInteger calls = new AtomicInteger();

        FlakyRemote() {
            super("remote");
        }

        @Override
        public ValueWrapper get(Object key) {
            calls.incrementAndGet();
            if (down.get()) {
                throw new org.springframework.dao.QueryTimeoutException("Redis command timed out");
            }
            return super.get(key);
        }

        @Override
        public void put(Object key, Object value) {
            calls.incrementAndGet();
            if (down.get()) {
                throw new org.springframework.dao.QueryTimeoutException("Redis command timed out");
            }
            super.put(key, value);
        }
    }

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final FlakyRemote remote = new FlakyRemote();

    private TwoLevelCache cache(Duration localTtl) {
        return new TwoLevelCache("availability", remote, localTtl, 1000, new RemoteCacheGuard(Duration.ofSeconds(5)), registry);
    }

    @Test
    void redisDownAndFiveHundredConcurrentMissesHitTheDatabaseOnce() throws Exception {
        remote.down.set(true);
        TwoLevelCache cache = cache(Duration.ofSeconds(1));
        AtomicInteger dbQueries = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);

        List<Future<String>> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 500; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return cache.get(1L, () -> {
                        dbQueries.incrementAndGet();
                        Thread.sleep(50); // a slow aggregate query
                        return "availability-of-event-1";
                    });
                }));
            }
            start.countDown();
            for (Future<String> f : results) {
                assertThat(f.get()).isEqualTo("availability-of-event-1");
            }
        }

        assertThat(dbQueries.get()).as("database queries for 500 concurrent requests").isEqualTo(1);
        // The guard opened after the first Redis failure, so Redis was not hammered either.
        assertThat(remote.calls.get()).isLessThanOrEqualTo(2);
    }

    @Test
    void redisHitFillsTheLocalCache() {
        remote.put(7L, "from-redis");
        TwoLevelCache cache = cache(Duration.ofSeconds(10));

        assertThat(cache.get(7L, () -> "from-db")).isEqualTo("from-redis");
        int callsAfterFirstRead = remote.calls.get();
        assertThat(cache.get(7L, () -> "from-db")).isEqualTo("from-redis");
        assertThat(remote.calls.get()).as("second read served locally").isEqualTo(callsAfterFirstRead);
    }

    @Test
    void evictClearsBothLevels() {
        TwoLevelCache cache = cache(Duration.ofSeconds(10));
        cache.get(3L, () -> "old");

        cache.evict(3L);

        assertThat(remote.get(3L)).isNull();
        assertThat(cache.get(3L, () -> "new")).isEqualTo("new");
    }

    @Test
    void localEntriesExpireSoStaleDataIsBounded() throws InterruptedException {
        remote.down.set(true);
        TwoLevelCache cache = cache(Duration.ofMillis(100));
        cache.get(5L, () -> "v1");

        Thread.sleep(250);

        assertThat(cache.get(5L, () -> "v2")).isEqualTo("v2");
    }

    @Test
    void failedLoadIsNotCachedAndWaitersSeeTheError() {
        TwoLevelCache cache = cache(Duration.ofSeconds(10));

        assertThatThrownBy(() -> cache.get(9L, () -> {
            throw new IllegalStateException("DB down");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(cache.get(9L, () -> "recovered")).isEqualTo("recovered");
    }

    @Test
    void metricsCountTheTierThatAnswered() {
        TwoLevelCache cache = cache(Duration.ofSeconds(10));
        cache.get(1L, () -> "x"); // miss -> DB
        cache.get(1L, () -> "x"); // local hit

        assertThat(registry.get("cache.gets").tag("result", "miss").counter().count()).isEqualTo(1);
        assertThat(registry.get("cache.gets").tag("tier", "local").counter().count()).isEqualTo(1);
    }
}
