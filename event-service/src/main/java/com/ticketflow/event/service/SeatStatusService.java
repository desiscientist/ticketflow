package com.ticketflow.event.service;

import com.ticketflow.event.domain.SeatStatus;
import com.ticketflow.event.repository.EventSeatRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Applies seat status changes that booking-service announces over Kafka, then invalidates
 * the cached seat map and availability for that event.
 *
 * <p>Ordering matters for cache invalidation: we evict AFTER the DB transaction commits.
 * Evicting before commit opens a race: a reader misses the cache, reads the OLD rows (not
 * committed yet), and puts the stale value back into the cache, where it stays until the TTL.
 */
@Service
public class SeatStatusService {

    private static final Logger log = LoggerFactory.getLogger(SeatStatusService.class);

    private final EventSeatRepository eventSeatRepository;
    private final CacheManager cacheManager;

    public SeatStatusService(EventSeatRepository eventSeatRepository, CacheManager cacheManager) {
        this.eventSeatRepository = eventSeatRepository;
        this.cacheManager = cacheManager;
    }

    @Transactional
    public int markHeld(long eventId, List<Long> seatIds, UUID bookingId, Instant occurredAt) {
        return apply(eventId, seatIds, SeatStatus.HELD, bookingId, occurredAt);
    }

    @Transactional
    public int markBooked(long eventId, List<Long> seatIds, UUID bookingId, Instant occurredAt) {
        return apply(eventId, seatIds, SeatStatus.BOOKED, bookingId, occurredAt);
    }

    @Transactional
    public int markAvailable(long eventId, List<Long> seatIds, Instant occurredAt) {
        return apply(eventId, seatIds, SeatStatus.AVAILABLE, null, occurredAt);
    }

    private int apply(long eventId, List<Long> seatIds, SeatStatus status, UUID bookingId, Instant occurredAt) {
        int changed = eventSeatRepository.applyStatus(eventId, seatIds, status, bookingId, occurredAt);
        if (changed < seatIds.size()) {
            // Expected for duplicates and out-of-order messages: last-writer-wins skipped them.
            log.debug("event={} status={} booking={}: {} of {} seats changed (rest were newer)",
                    eventId, status, bookingId, changed, seatIds.size());
        }
        if (changed > 0) {
            evictAfterCommit(eventId);
        }
        return changed;
    }

    private void evictAfterCommit(long eventId) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                evict(CacheNames.SEAT_MAP, eventId);
                evict(CacheNames.AVAILABILITY, eventId);
            }
        });
    }

    private void evict(String cacheName, long eventId) {
        Cache cache = cacheManager.getCache(cacheName);
        if (cache != null) {
            cache.evict(eventId);
        }
    }
}
