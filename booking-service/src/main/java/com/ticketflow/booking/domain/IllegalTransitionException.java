package com.ticketflow.booking.domain;

import com.ticketflow.common.web.ApiException;
import org.springframework.http.HttpStatus;

import java.util.Map;
import java.util.UUID;

/** Thrown when code tries a transition the state machine does not allow (e.g. CANCELLED -> CONFIRMED). */
public class IllegalTransitionException extends ApiException {

    public IllegalTransitionException(UUID bookingId, BookingStatus from, BookingStatus to) {
        super(HttpStatus.CONFLICT, "ILLEGAL_BOOKING_TRANSITION",
                "Booking " + bookingId + " cannot move from " + from + " to " + to,
                Map.of("bookingId", bookingId.toString(), "currentStatus", from.name()));
    }
}
