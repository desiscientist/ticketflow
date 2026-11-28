package com.ticketflow.booking.dto;

import com.ticketflow.booking.domain.Booking;
import com.ticketflow.booking.domain.BookingStatus;
import com.ticketflow.booking.domain.CancelReason;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record BookingView(
        UUID id,
        long eventId,
        BookingStatus status,
        List<Long> seatIds,
        long amountCents,
        Instant holdExpiresAt,
        CancelReason cancelReason,
        Instant createdAt,
        Instant updatedAt) {

    public static BookingView of(Booking b) {
        return new BookingView(b.getId(), b.getEventId(), b.getStatus(), b.getSeatIds(), b.getAmountCents(),
                b.getHoldExpiresAt(), b.getCancelReason(), b.getCreatedAt(), b.getUpdatedAt());
    }
}
