package com.ticketflow.booking.domain;

public enum CancelReason {
    /** The hold window passed without a successful payment. */
    HOLD_EXPIRED,
    /** payment-service reported a declined or failed payment. */
    PAYMENT_FAILED,
    /** The user released the seats themselves. */
    USER_CANCELLED
}
