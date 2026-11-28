package com.ticketflow.booking.web;

import com.ticketflow.booking.dto.BookingView;
import com.ticketflow.booking.dto.HoldSeatsRequest;
import com.ticketflow.booking.service.BookingService;
import com.ticketflow.common.web.Headers;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.data.domain.Page;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.UUID;

/**
 * The user id comes from the X-User-Id header, which the gateway sets from the verified
 * JWT (and strips from incoming requests). It is never taken from the request body.
 */
@RestController
@RequestMapping("/api/bookings")
@Validated
public class BookingController {

    private final BookingService bookingService;

    public BookingController(BookingService bookingService) {
        this.bookingService = bookingService;
    }

    /** Hold seats: 201 with a PENDING booking, or 409 SEAT_UNAVAILABLE. Payment starts asynchronously. */
    @PostMapping
    public ResponseEntity<BookingView> hold(@RequestHeader(Headers.USER_ID) String userId,
                                            @Valid @RequestBody HoldSeatsRequest request) {
        BookingView booking = bookingService.hold(userId, request);
        return ResponseEntity.created(URI.create("/api/bookings/" + booking.id())).body(booking);
    }

    /** Poll this to see PENDING turn into CONFIRMED or CANCELLED. */
    @GetMapping("/{bookingId}")
    public BookingView get(@RequestHeader(Headers.USER_ID) String userId, @PathVariable UUID bookingId) {
        return bookingService.get(userId, bookingId);
    }

    @GetMapping
    public Page<BookingView> list(@RequestHeader(Headers.USER_ID) String userId,
                                  @RequestParam(defaultValue = "0") @Min(0) int page,
                                  @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return bookingService.list(userId, page, size);
    }

    /** Release a PENDING hold. Confirmed bookings cannot be cancelled here (409). */
    @DeleteMapping("/{bookingId}")
    public BookingView cancel(@RequestHeader(Headers.USER_ID) String userId, @PathVariable UUID bookingId) {
        return bookingService.cancel(userId, bookingId);
    }
}
