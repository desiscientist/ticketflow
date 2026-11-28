package com.ticketflow.common.events;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Published (through the outbox) when seats are held and a PENDING booking exists.
 * Consumed by payment-service (to charge) and event-service (to mark seats HELD).
 *
 * @param messageId  unique id of this message; consumers use it to drop duplicates
 * @param occurredAt when the state change happened; event-service uses it for last-writer-wins
 */
public record BookingCreatedEvent(
        UUID messageId,
        Instant occurredAt,
        UUID bookingId,
        String userId,
        long eventId,
        List<Long> seatIds,
        long amountCents,
        Instant holdExpiresAt) {
}
