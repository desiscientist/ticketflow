package com.ticketflow.booking.domain;

import java.util.Set;

/**
 * The booking state machine:
 * <pre>
 *            payment succeeded
 *   PENDING ─────────────────────▶ CONFIRMED   (terminal)
 *      │
 *      │ payment failed / hold expired / user cancelled
 *      ▼
 *   CANCELLED                                  (terminal)
 * </pre>
 * Terminal states never change. A late "payment succeeded" for a CANCELLED booking is
 * NOT allowed to resurrect it: payment-service refunds instead.
 */
public enum BookingStatus {
    PENDING,
    CONFIRMED,
    CANCELLED;

    public Set<BookingStatus> allowedNext() {
        return switch (this) {
            case PENDING -> Set.of(CONFIRMED, CANCELLED);
            case CONFIRMED, CANCELLED -> Set.of();
        };
    }

    public boolean canMoveTo(BookingStatus next) {
        return allowedNext().contains(next);
    }

    public boolean isActive() {
        return this == PENDING || this == CONFIRMED;
    }
}
