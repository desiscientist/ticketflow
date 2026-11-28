package com.ticketflow.event.config;

import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.type.TypeFactory;
import com.ticketflow.event.cache.RemoteCacheGuard;
import com.ticketflow.event.cache.TwoLevelCacheManager;
import com.ticketflow.event.dto.Views.Availability;
import com.ticketflow.event.dto.Views.EventCatalog;
import com.ticketflow.event.dto.Views.EventDetails;
import com.ticketflow.event.dto.Views.EventSummary;
import com.ticketflow.event.dto.Views.PageView;
import com.ticketflow.event.dto.Views.SeatMap;
import com.ticketflow.event.service.CacheNames;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.CachingConfigurer;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.interceptor.CacheErrorHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.serializer.Jackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext.SerializationPair;

import java.time.Duration;
import java.util.Map;

/**
 * Two-level cache: a per-instance Caffeine L1 (about 1 s for seat data) in front of a shared
 * Redis L2. See {@link com.ticketflow.event.cache.TwoLevelCache} for why.
 *
 * <ul>
 *   <li><b>order = HIGHEST_PRECEDENCE</b>: the cache check runs BEFORE the @Transactional
 *       interceptor, so a cache hit never opens a transaction or borrows a DB connection.</li>
 *   <li><b>Typed JSON per cache</b> in Redis: no class names stored, readable with redis-cli.</li>
 *   <li><b>Redis failure = cache miss</b>, served from L1 or, once per key, from Postgres.</li>
 * </ul>
 * Set CACHE_TYPE=none to switch caching off (used to measure how much DB load it saves);
 * Spring Boot then installs a no-op cache manager instead of this one.
 */
@Configuration
@EnableCaching(order = Ordered.HIGHEST_PRECEDENCE)
public class CacheConfig implements CachingConfigurer {

    private static final Logger log = LoggerFactory.getLogger(CacheConfig.class);

    private final MeterRegistry meterRegistry;

    public CacheConfig(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    @Bean
    @ConditionalOnProperty(name = "spring.cache.type", havingValue = "redis", matchIfMissing = true)
    public CacheManager cacheManager(
            RedisConnectionFactory connectionFactory,
            ObjectMapper objectMapper,
            // Redis (L2) TTLs: a safety net, data is evicted explicitly when it changes.
            @Value("${ticketflow.cache.ttl.event-list:60s}") Duration listTtl,
            @Value("${ticketflow.cache.ttl.event-details:10m}") Duration detailsTtl,
            @Value("${ticketflow.cache.ttl.seat-map:10s}") Duration seatMapTtl,
            @Value("${ticketflow.cache.ttl.availability:10s}") Duration availabilityTtl,
            @Value("${ticketflow.cache.ttl.catalog:1h}") Duration catalogTtl,
            // Local (L1) TTLs: how stale another instance's copy may be after a change.
            @Value("${ticketflow.cache.local-ttl.event-list:5s}") Duration localListTtl,
            @Value("${ticketflow.cache.local-ttl.event-details:30s}") Duration localDetailsTtl,
            @Value("${ticketflow.cache.local-ttl.seat-map:1s}") Duration localSeatMapTtl,
            @Value("${ticketflow.cache.local-ttl.availability:1s}") Duration localAvailabilityTtl,
            @Value("${ticketflow.cache.local-ttl.catalog:60s}") Duration localCatalogTtl,
            @Value("${ticketflow.cache.redis-cooldown:5s}") Duration redisCooldown) {

        TypeFactory types = objectMapper.getTypeFactory();
        JavaType eventPage = types.constructParametricType(PageView.class, EventSummary.class);
        RedisCacheManager redis = RedisCacheManager.builder(connectionFactory)
                .withInitialCacheConfigurations(Map.of(
                        CacheNames.EVENT_LIST, redisConfig(objectMapper, eventPage, listTtl),
                        CacheNames.EVENT_DETAILS, redisConfig(objectMapper, types.constructType(EventDetails.class), detailsTtl),
                        CacheNames.SEAT_MAP, redisConfig(objectMapper, types.constructType(SeatMap.class), seatMapTtl),
                        CacheNames.AVAILABILITY, redisConfig(objectMapper, types.constructType(Availability.class), availabilityTtl),
                        CacheNames.CATALOG, redisConfig(objectMapper, types.constructType(EventCatalog.class), catalogTtl)))
                .disableCreateOnMissingCache()
                .build();
        redis.afterPropertiesSet();

        Map<String, Duration> localTtls = Map.of(
                CacheNames.EVENT_LIST, localListTtl,
                CacheNames.EVENT_DETAILS, localDetailsTtl,
                CacheNames.SEAT_MAP, localSeatMapTtl,
                CacheNames.AVAILABILITY, localAvailabilityTtl,
                CacheNames.CATALOG, localCatalogTtl);
        return new TwoLevelCacheManager(redis, localTtls, Duration.ofSeconds(1),
                new RemoteCacheGuard(redisCooldown), meterRegistry);
    }

    private static RedisCacheConfiguration redisConfig(ObjectMapper objectMapper, JavaType type, Duration ttl) {
        return RedisCacheConfiguration.defaultCacheConfig()
                .entryTtl(ttl)
                .disableCachingNullValues()
                .prefixCacheNameWith("ticketflow:")
                .serializeValuesWith(SerializationPair.fromSerializer(new Jackson2JsonRedisSerializer<>(objectMapper, type)));
    }

    /** Last line of defence: anything the two-level cache did not absorb is logged, never fatal. */
    @Override
    public CacheErrorHandler errorHandler() {
        return new CacheErrorHandler() {
            @Override
            public void handleCacheGetError(RuntimeException e, Cache cache, Object key) {
                failed("get", cache, e);
            }

            @Override
            public void handleCachePutError(RuntimeException e, Cache cache, Object key, Object value) {
                failed("put", cache, e);
            }

            @Override
            public void handleCacheEvictError(RuntimeException e, Cache cache, Object key) {
                failed("evict", cache, e);
            }

            @Override
            public void handleCacheClearError(RuntimeException e, Cache cache) {
                failed("clear", cache, e);
            }
        };
    }

    private void failed(String operation, Cache cache, RuntimeException e) {
        log.warn("Cache {} failed on '{}', falling back to the database: {}", operation, cache.getName(), e.toString());
        Counter.builder("ticketflow.cache.errors")
                .tag("cache", cache.getName())
                .tag("operation", operation)
                .register(meterRegistry)
                .increment();
    }
}
