package com.ticketflow.booking.catalog;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.ticketflow.common.web.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Duration;
import java.util.Map;

/**
 * Fetches an event's seats and prices from event-service.
 *
 * <p>A synchronous call on the booking hot path would make booking-service only as available
 * as event-service. But seat ids and prices never change once an event exists, so we cache
 * them in memory: during a flash sale, event-service is called once per event per instance,
 * not once per booking. Caffeine's {@code get(key, loader)} also merges concurrent misses
 * into one HTTP call, so there is no stampede on a cold start.
 */
@Component
public class EventCatalogClient {

    private final RestClient restClient;
    private final Cache<Long, CachedCatalog> cache;

    public EventCatalogClient(RestClient.Builder builder,
                              @Value("${ticketflow.event-service.base-url}") String baseUrl,
                              @Value("${ticketflow.event-service.catalog-cache-ttl:5m}") Duration cacheTtl) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofSeconds(1));
        requestFactory.setReadTimeout(Duration.ofSeconds(3));
        this.restClient = builder.baseUrl(baseUrl).requestFactory(requestFactory).build();
        this.cache = Caffeine.newBuilder()
                .expireAfterWrite(cacheTtl)
                .maximumSize(10_000)
                .build();
    }

    public CachedCatalog get(long eventId) {
        return cache.get(eventId, this::fetch);
    }

    private CachedCatalog fetch(long eventId) {
        try {
            EventCatalog catalog = restClient.get()
                    .uri("/internal/events/{id}/catalog", eventId)
                    .retrieve()
                    .body(EventCatalog.class);
            if (catalog == null) {
                throw new IllegalStateException("Empty catalog response for event " + eventId);
            }
            return new CachedCatalog(catalog, catalog.priceBySeat());
        } catch (HttpClientErrorException.NotFound e) {
            throw ApiException.notFound("Event", eventId);
        } catch (ResourceAccessException e) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "CATALOG_UNAVAILABLE",
                    "Event information is temporarily unavailable, please retry");
        } catch (RestClientException e) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "CATALOG_ERROR",
                    "Could not load event information: " + e.getMessage());
        }
    }

    /** The catalog plus a precomputed price lookup (built once per cache fill, not per booking). */
    public record CachedCatalog(EventCatalog catalog, Map<Long, Long> priceBySeat) {
    }
}
