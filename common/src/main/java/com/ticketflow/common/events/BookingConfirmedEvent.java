package com.ticketflow.common.events;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Published when payment succeeded and the booking moved PENDING -> CONFIRMED. */
public record BookingConfirmedEvent(
        UUID messageId,
        Instant occurredAt,
        UUID bookingId,
        String userId,
        long eventId,
        List<Long> seatIds,
        long amountCents) {
}
