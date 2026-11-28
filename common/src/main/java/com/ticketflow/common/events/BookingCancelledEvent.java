package com.ticketflow.common.events;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Published when a booking moved PENDING -> CANCELLED (payment failed, hold expired,
 * or the user cancelled). Seats go back on sale; payment-service refunds if it had charged.
 */
public record BookingCancelledEvent(
        UUID messageId,
        Instant occurredAt,
        UUID bookingId,
        String userId,
        long eventId,
        List<Long> seatIds,
        String reason) {
}
