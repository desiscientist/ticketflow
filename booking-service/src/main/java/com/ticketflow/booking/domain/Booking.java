package com.ticketflow.booking.domain;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Aggregate root. All state changes go through {@link #confirm} and {@link #cancel},
 * which enforce the state machine in {@link BookingStatus}; nothing outside this class
 * can set the status directly.
 */
@Entity
@Table(name = "bookings")
public class Booking {

    @Id
    private UUID id;

    @Column(name = "user_id", nullable = false, updatable = false)
    private String userId;

    @Column(name = "event_id", nullable = false, updatable = false)
    private long eventId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private BookingStatus status;

    @Column(name = "amount_cents", nullable = false, updatable = false)
    private long amountCents;

    @Column(name = "hold_expires_at", nullable = false, updatable = false)
    private Instant holdExpiresAt;

    @Enumerated(EnumType.STRING)
    @Column(name = "cancel_reason")
    private CancelReason cancelReason;

    /** Optimistic lock. Wrapper type: null means "new entity" to Spring Data, so save() inserts. */
    @Version
    private Long version;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @OneToMany(mappedBy = "booking", cascade = CascadeType.ALL, orphanRemoval = true)
    private List<BookingSeat> seats = new ArrayList<>();

    protected Booking() {
    }

    /** Creates a PENDING booking holding the given seats (seatId -> price) until holdExpiresAt. */
    public static Booking hold(UUID id, String userId, long eventId, Map<Long, Long> seatPrices,
                               Instant now, Instant holdExpiresAt) {
        if (seatPrices.isEmpty()) {
            throw new IllegalArgumentException("A booking needs at least one seat");
        }
        Booking booking = new Booking();
        booking.id = id;
        booking.userId = userId;
        booking.eventId = eventId;
        booking.status = BookingStatus.PENDING;
        booking.holdExpiresAt = holdExpiresAt;
        booking.createdAt = now;
        booking.updatedAt = now;
        long total = 0;
        for (Map.Entry<Long, Long> seat : seatPrices.entrySet()) {
            booking.seats.add(new BookingSeat(booking, seat.getKey(), eventId, seat.getValue()));
            total += seat.getValue();
        }
        booking.amountCents = total;
        return booking;
    }

    public void confirm(Instant now) {
        moveTo(BookingStatus.CONFIRMED, now);
    }

    public void cancel(CancelReason reason, Instant now) {
        moveTo(BookingStatus.CANCELLED, now);
        this.cancelReason = reason;
    }

    public boolean isHoldExpired(Instant now) {
        return status == BookingStatus.PENDING && !now.isBefore(holdExpiresAt);
    }

    private void moveTo(BookingStatus next, Instant now) {
        if (!status.canMoveTo(next)) {
            throw new IllegalTransitionException(id, status, next);
        }
        this.status = next;
        this.updatedAt = now;
        seats.forEach(seat -> seat.setStatus(next));
    }

    public UUID getId() {
        return id;
    }

    public String getUserId() {
        return userId;
    }

    public long getEventId() {
        return eventId;
    }

    public BookingStatus getStatus() {
        return status;
    }

    public long getAmountCents() {
        return amountCents;
    }

    public Instant getHoldExpiresAt() {
        return holdExpiresAt;
    }

    public CancelReason getCancelReason() {
        return cancelReason;
    }

    public Long getVersion() {
        return version;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public List<BookingSeat> getSeats() {
        return Collections.unmodifiableList(seats);
    }

    public List<Long> getSeatIds() {
        return seats.stream().map(BookingSeat::getSeatId).sorted().toList();
    }
}
