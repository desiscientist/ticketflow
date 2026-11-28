package com.ticketflow.booking.dto;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.util.List;

/** POST /api/bookings body. The per-booking seat limit stops one user from hoarding a section. */
public record HoldSeatsRequest(
        @NotNull @Positive Long eventId,
        @NotEmpty @Size(max = 6, message = "you can hold at most 6 seats per booking")
        List<@NotNull @Positive Long> seatIds) {
}
