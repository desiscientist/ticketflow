package com.ticketflow.event.messaging;

import com.ticketflow.common.events.BookingCancelledEvent;
import com.ticketflow.common.events.BookingConfirmedEvent;
import com.ticketflow.common.events.BookingCreatedEvent;
import com.ticketflow.common.kafka.Topics;
import com.ticketflow.event.service.SeatStatusService;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Keeps the seat map in step with booking-service. Each handler is idempotent
 * (last-writer-wins on occurredAt), so redelivered or reordered messages are harmless.
 * If the DB is down, the handler throws and the shared error handler retries with
 * backoff, then sends the message to the DLT.
 */
@Component
public class BookingEventsListener {

    private final SeatStatusService seatStatusService;

    public BookingEventsListener(SeatStatusService seatStatusService) {
        this.seatStatusService = seatStatusService;
    }

    @KafkaListener(topics = Topics.BOOKING_CREATED)
    public void onCreated(BookingCreatedEvent event) {
        seatStatusService.markHeld(event.eventId(), event.seatIds(), event.bookingId(), event.occurredAt());
    }

    @KafkaListener(topics = Topics.BOOKING_CONFIRMED)
    public void onConfirmed(BookingConfirmedEvent event) {
        seatStatusService.markBooked(event.eventId(), event.seatIds(), event.bookingId(), event.occurredAt());
    }

    @KafkaListener(topics = Topics.BOOKING_CANCELLED)
    public void onCancelled(BookingCancelledEvent event) {
        seatStatusService.markAvailable(event.eventId(), event.seatIds(), event.occurredAt());
    }
}
