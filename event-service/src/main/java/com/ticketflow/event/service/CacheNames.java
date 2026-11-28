package com.ticketflow.event.service;

/**
 * Cache names and why each has the TTL it has (configured in CacheConfig).
 * TTLs are a safety net only: correctness comes from explicit eviction when data changes.
 */
public final class CacheNames {

    /** Upcoming-events pages. Changes only when an event is created. */
    public static final String EVENT_LIST = "event-list";
    /** One event's details. Practically immutable. */
    public static final String EVENT_DETAILS = "event-details";
    /** Full seat map (5,000 seats). Evicted whenever any seat of the event changes status. */
    public static final String SEAT_MAP = "seat-map";
    /** Per-section counts. Evicted together with the seat map. */
    public static final String AVAILABILITY = "availability";
    /** Seat ids and prices, used by booking-service. Immutable once the event exists. */
    public static final String CATALOG = "catalog";

    private CacheNames() {
    }
}
