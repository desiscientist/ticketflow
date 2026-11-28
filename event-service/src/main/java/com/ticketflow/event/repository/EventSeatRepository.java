package com.ticketflow.event.repository;

import com.ticketflow.event.domain.EventSeat;
import com.ticketflow.event.domain.SeatStatus;
import com.ticketflow.event.dto.Views.CatalogSeat;
import com.ticketflow.event.dto.Views.SeatView;
import com.ticketflow.event.dto.Views.SectionStatusCount;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface EventSeatRepository extends JpaRepository<EventSeat, EventSeat.Key> {

    /** Prices every seat of the venue for a new event in one INSERT ... SELECT. */
    @Modifying
    @Query(value = """
            INSERT INTO event_seats (event_id, seat_id, price_cents)
            SELECT :eventId, s.id,
                   COALESCE(CAST(CAST(:sectionPricesJson AS jsonb) ->> s.section AS BIGINT), :defaultPriceCents)
            FROM seats s
            WHERE s.venue_id = :venueId
            """, nativeQuery = true)
    int createForEvent(long eventId, long venueId, String sectionPricesJson, long defaultPriceCents);

    @Query("""
            select new com.ticketflow.event.dto.Views$SeatView(
                s.id, s.section, s.seatRow, s.seatNumber, es.priceCents, es.status)
            from EventSeat es join Seat s on s.id = es.id.seatId
            where es.id.eventId = :eventId
            order by s.section, s.seatRow, s.seatNumber
            """)
    List<SeatView> findSeatMap(long eventId);

    @Query("""
            select new com.ticketflow.event.dto.Views$SectionStatusCount(
                s.section, es.status, count(es), min(es.priceCents))
            from EventSeat es join Seat s on s.id = es.id.seatId
            where es.id.eventId = :eventId
            group by s.section, es.status
            order by s.section
            """)
    List<SectionStatusCount> countBySectionAndStatus(long eventId);

    @Query("""
            select new com.ticketflow.event.dto.Views$CatalogSeat(es.id.seatId, es.priceCents)
            from EventSeat es where es.id.eventId = :eventId
            order by es.id.seatId
            """)
    List<CatalogSeat> findCatalog(long eventId);

    @Query("select min(es.priceCents) from EventSeat es where es.id.eventId = :eventId")
    Long minPrice(long eventId);

    @Query("select max(es.priceCents) from EventSeat es where es.id.eventId = :eventId")
    Long maxPrice(long eventId);

    @Query("select count(es) from EventSeat es where es.id.eventId = :eventId")
    long countSeats(long eventId);

    /**
     * Last-writer-wins status update. The row changes only if this message is NEWER than
     * the last one applied, so:
     * <ul>
     *   <li>a duplicate message (same timestamp) is a no-op: idempotent,</li>
     *   <li>an old message delivered late (e.g. "held" after "confirmed") is ignored.</li>
     * </ul>
     * Returns the number of seats actually changed.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update EventSeat es
            set es.status = :status, es.bookingId = :bookingId, es.statusUpdatedAt = :occurredAt
            where es.id.eventId = :eventId
              and es.id.seatId in :seatIds
              and es.statusUpdatedAt < :occurredAt
            """)
    int applyStatus(long eventId, Collection<Long> seatIds, SeatStatus status, UUID bookingId, Instant occurredAt);
}
