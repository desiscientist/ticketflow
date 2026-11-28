package com.ticketflow.booking.lock;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Distributed seat locks in Redis.
 *
 * <p>Key design: {@code seat-lock:{eventId}:seatId}. The braces are a Redis Cluster
 * "hash tag": all seats of one event hash to the same slot, which a multi-key Lua script
 * requires. Value = booking id (the owner). TTL = hold time + grace, so a crashed
 * instance can never lock a seat forever.
 *
 * <p><b>If Redis is down</b> (and fail-open is on) we do NOT reject bookings. We return a
 * "degraded" result and let the Postgres partial unique index decide: still correct, just
 * slower under contention, because every loser now costs a DB round trip instead of a
 * Redis one. Correctness never depends on Redis; only performance does.
 */
@Service
public class SeatLockService {

    private static final Logger log = LoggerFactory.getLogger(SeatLockService.class);

    private final StringRedisTemplate redis;
    private final boolean failOpen;
    @SuppressWarnings("rawtypes") // Spring Data Redis maps a Lua table to a raw List
    private final RedisScript<List> acquireScript;
    private final RedisScript<Long> releaseScript;
    private final RedisScript<Long> markSoldScript;
    private final Counter acquired;
    private final Counter contended;
    private final Counter unavailable;

    public SeatLockService(StringRedisTemplate redis, MeterRegistry meterRegistry,
                           @Value("${ticketflow.booking.lock.fail-open:true}") boolean failOpen) {
        this.redis = redis;
        this.failOpen = failOpen;
        this.acquireScript = RedisScript.of(new ClassPathResource("scripts/acquire_seats.lua"), List.class);
        this.releaseScript = RedisScript.of(new ClassPathResource("scripts/release_seats.lua"), Long.class);
        this.markSoldScript = RedisScript.of(new ClassPathResource("scripts/mark_sold.lua"), Long.class);
        // One metric, three outcomes. "contended" / total = lock contention rate on the dashboard.
        this.acquired = lockCounter(meterRegistry, "acquired");
        this.contended = lockCounter(meterRegistry, "contended");
        this.unavailable = lockCounter(meterRegistry, "redis_unavailable");
    }

    public LockResult acquire(long eventId, List<Long> seatIds, UUID owner, Duration ttl) {
        try {
            List<?> taken = redis.execute(acquireScript, keys(eventId, seatIds),
                    owner.toString(), String.valueOf(ttl.toMillis()));
            if (taken == null || taken.isEmpty()) {
                acquired.increment();
                return LockResult.success();
            }
            contended.increment();
            List<Long> takenSeats = new ArrayList<>(taken.size());
            for (Object position : taken) {
                takenSeats.add(seatIds.get(((Number) position).intValue() - 1));
            }
            return LockResult.taken(takenSeats);
        } catch (DataAccessException e) {
            unavailable.increment();
            if (!failOpen) {
                throw e;
            }
            log.warn("Redis unavailable while locking seats {} of event {}; relying on the DB unique index: {}",
                    seatIds, eventId, e.toString());
            return LockResult.redisUnavailable();
        }
    }

    /** Best effort: if Redis is down, the TTL frees the seats anyway. */
    public void release(long eventId, List<Long> seatIds, UUID owner) {
        try {
            redis.execute(releaseScript, keys(eventId, seatIds), owner.toString());
        } catch (DataAccessException e) {
            log.warn("Could not release seat locks {} of event {} (TTL will expire them): {}",
                    seatIds, eventId, e.toString());
        }
    }

    /** Best effort: the DB already says CONFIRMED, this only makes later rejections cheaper. */
    public void markSold(long eventId, List<Long> seatIds, UUID owner) {
        try {
            redis.execute(markSoldScript, keys(eventId, seatIds), owner.toString());
        } catch (DataAccessException e) {
            log.warn("Could not mark seats {} of event {} as sold in Redis: {}", seatIds, eventId, e.toString());
        }
    }

    static String key(long eventId, long seatId) {
        return "seat-lock:{" + eventId + "}:" + seatId;
    }

    private static List<String> keys(long eventId, List<Long> seatIds) {
        return seatIds.stream().map(seatId -> key(eventId, seatId)).toList();
    }

    private static Counter lockCounter(MeterRegistry registry, String result) {
        return Counter.builder("ticketflow.seat.lock.attempts")
                .description("Seat lock attempts by outcome")
                .tag("result", result)
                .register(registry);
    }
}
