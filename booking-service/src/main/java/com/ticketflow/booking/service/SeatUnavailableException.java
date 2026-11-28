package com.ticketflow.booking.service;

import com.ticketflow.common.web.ApiException;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.Map;

/** 409: someone else holds or bought (some of) these seats. The response lists which ones. */
public class SeatUnavailableException extends ApiException {

    public SeatUnavailableException(long eventId, List<Long> seatIds) {
        super(HttpStatus.CONFLICT, "SEAT_UNAVAILABLE",
                "Seats " + seatIds + " of event " + eventId + " are no longer available",
                Map.of("eventId", eventId, "seatIds", seatIds));
    }
}
