package com.ticketflow.payment.messaging;

import com.ticketflow.common.events.BookingCancelledEvent;
import com.ticketflow.common.events.BookingCreatedEvent;
import com.ticketflow.common.kafka.Topics;
import com.ticketflow.payment.service.PaymentService;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Topics have 6 partitions, keyed by booking id, so concurrency 6 means up to 6 payments in
 * parallel per instance, and all messages of one booking still go through one consumer in order.
 */
@Component
public class BookingEventsListener {

    private final PaymentService paymentService;

    public BookingEventsListener(PaymentService paymentService) {
        this.paymentService = paymentService;
    }

    @KafkaListener(topics = Topics.BOOKING_CREATED, concurrency = "${ticketflow.payment.concurrency:6}")
    public void onBookingCreated(BookingCreatedEvent event) {
        paymentService.processBookingCreated(event);
    }

    @KafkaListener(topics = Topics.BOOKING_CANCELLED)
    public void onBookingCancelled(BookingCancelledEvent event) {
        paymentService.processBookingCancelled(event);
    }
}
