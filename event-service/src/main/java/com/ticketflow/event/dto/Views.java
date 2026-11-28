package com.ticketflow.event.dto;

import com.ticketflow.event.domain.EventCategory;
import com.ticketflow.event.domain.EventStatus;
import com.ticketflow.event.domain.SeatStatus;

import java.time.Instant;
import java.util.List;

/**
 * Response shapes. They are immutable records, which makes them safe to cache in Redis:
 * every cached value is a self-contained record, never a JPA entity (which could carry
 * lazy proxies and break when deserialized).
 */
public final class Views {

    private Views() {
    }

    public record VenueView(Long id, String name, String city, long totalSeats, List<SectionView> sections) {
    }

    public record SectionView(String name, long seats) {
    }

    public record EventSummary(
            Long id, String name, EventCategory category, Instant startsAt, EventStatus status,
            Long venueId, String venueName, String city) {
    }

    public record EventDetails(
            Long id, String name, EventCategory category, Instant startsAt, EventStatus status,
            Long venueId, String venueName, String city,
            long totalSeats, long minPriceCents, long maxPriceCents) {
    }

    /** One seat on the seat map. */
    public record SeatView(Long seatId, String section, int row, int number, long priceCents, SeatStatus status) {
    }

    public record SeatMap(Long eventId, List<SeatView> seats) {
    }

    public record SectionAvailability(String section, long total, long available, long minPriceCents) {
    }

    public record Availability(
            Long eventId, long total, long available, long held, long booked, List<SectionAvailability> sections) {
    }

    /** Internal: what booking-service needs to validate and price a booking. */
    public record CatalogSeat(Long seatId, long priceCents) {
    }

    public record EventCatalog(Long eventId, EventStatus status, Instant startsAt, List<CatalogSeat> seats) {
    }

    /** Page wrapper we control (Spring's PageImpl does not deserialize cleanly from a cache). */
    public record PageView<T>(List<T> content, int page, int size, long totalElements, int totalPages) {
    }

    /** Raw aggregate row: seat count per (section, status). */
    public record SectionStatusCount(String section, SeatStatus status, long count, long minPriceCents) {
    }
}
