package com.ticketflow.booking.catalog;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * booking-service's view of an event: is it on sale, and what does each seat cost.
 * Mirrors event-service's /internal/events/{id}/catalog response.
 */
public record EventCatalog(Long eventId, String status, Instant startsAt, List<Seat> seats) {

    public record Seat(Long seatId, long priceCents) {
    }

    public boolean isOnSale() {
        return "ON_SALE".equals(status);
    }

    /** seatId -> price, for O(1) validation of requested seats. */
    public Map<Long, Long> priceBySeat() {
        return seats.stream().collect(Collectors.toUnmodifiableMap(Seat::seatId, Seat::priceCents));
    }
}
