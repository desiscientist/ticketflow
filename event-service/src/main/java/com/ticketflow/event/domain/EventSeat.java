package com.ticketflow.event.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;

import java.io.Serializable;
import java.time.Instant;
import java.util.UUID;

/**
 * A seat's price and display status for one event. Status changes are applied with bulk
 * UPDATEs in EventSeatRepository, guarded by status_updated_at (last-writer-wins).
 */
@Entity
@Table(name = "event_seats")
public class EventSeat {

    @EmbeddedId
    private Key id;

    @Column(name = "price_cents", nullable = false)
    private long priceCents;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private SeatStatus status;

    @Column(name = "booking_id")
    private UUID bookingId;

    @Column(name = "status_updated_at", nullable = false)
    private Instant statusUpdatedAt;

    protected EventSeat() {
    }

    public Key getId() {
        return id;
    }

    public long getPriceCents() {
        return priceCents;
    }

    public SeatStatus getStatus() {
        return status;
    }

    public UUID getBookingId() {
        return bookingId;
    }

    public Instant getStatusUpdatedAt() {
        return statusUpdatedAt;
    }

    @Embeddable
    public record Key(
            @Column(name = "event_id") Long eventId,
            @Column(name = "seat_id") Long seatId) implements Serializable {
    }
}
