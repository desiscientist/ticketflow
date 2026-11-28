package com.ticketflow.common.events;

import java.time.Instant;
import java.util.UUID;

public record PaymentFailedEvent(
        UUID messageId,
        Instant occurredAt,
        UUID paymentId,
        UUID bookingId,
        long amountCents,
        String reason) {
}
