package com.ticketflow.payment.domain;

/**
 * PROCESSING -> SUCCEEDED | FAILED          (charge finished)
 * PROCESSING -> CANCELLED                   (booking cancelled mid-charge: voided)
 * SUCCEEDED  -> REFUNDED                    (booking cancelled after we were paid)
 * (none)     -> CANCELLED                   (booking.cancelled arrived before booking.created)
 */
public enum PaymentStatus {
    PROCESSING, SUCCEEDED, FAILED, REFUNDED, CANCELLED;

    public boolean isFinal() {
        return this != PROCESSING;
    }
}
