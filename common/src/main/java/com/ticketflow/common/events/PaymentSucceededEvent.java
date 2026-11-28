package com.ticketflow.common.events;

import java.time.Instant;
import java.util.UUID;

public record PaymentSucceededEvent(
        UUID messageId,
        Instant occurredAt,
        UUID paymentId,
        UUID bookingId,
        long amountCents) {
}
