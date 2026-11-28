package com.ticketflow.booking.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.MapsId;
import jakarta.persistence.Table;

import java.io.Serializable;
import java.util.UUID;

/** One seat inside a booking. Its status mirrors the booking's so the partial unique index works. */
@Entity
@Table(name = "booking_seats")
public class BookingSeat {

    @EmbeddedId
    private Key id;

    @MapsId("bookingId")
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "booking_id")
    private Booking booking;

    @Column(name = "event_id", nullable = false)
    private long eventId;

    @Column(name = "price_cents", nullable = false)
    private long priceCents;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private BookingStatus status;

    protected BookingSeat() {
    }

    BookingSeat(Booking booking, long seatId, long eventId, long priceCents) {
        this.id = new Key(booking.getId(), seatId);
        this.booking = booking;
        this.eventId = eventId;
        this.priceCents = priceCents;
        this.status = booking.getStatus();
    }

    void setStatus(BookingStatus status) {
        this.status = status;
    }

    public long getSeatId() {
        return id.seatId();
    }

    public long getEventId() {
        return eventId;
    }

    public long getPriceCents() {
        return priceCents;
    }

    public BookingStatus getStatus() {
        return status;
    }

    @Embeddable
    public record Key(
            @Column(name = "booking_id") UUID bookingId,
            @Column(name = "seat_id") Long seatId) implements Serializable {
    }
}
