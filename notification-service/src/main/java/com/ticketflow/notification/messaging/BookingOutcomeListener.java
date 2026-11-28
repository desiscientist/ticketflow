package com.ticketflow.notification.messaging;

import com.ticketflow.common.events.BookingCancelledEvent;
import com.ticketflow.common.events.BookingConfirmedEvent;
import com.ticketflow.common.kafka.Topics;
import com.ticketflow.notification.service.NotificationService;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Listens to BOOKING outcomes, not raw payment events. "Payment succeeded" does not always
 * mean "booking confirmed" (a payment can land after the hold expired, and then it is
 * refunded), so emailing on payment.succeeded could promise seats the user does not have.
 */
@Component
public class BookingOutcomeListener {

    private final NotificationService notificationService;

    public BookingOutcomeListener(NotificationService notificationService) {
        this.notificationService = notificationService;
    }

    @KafkaListener(topics = Topics.BOOKING_CONFIRMED)
    public void onConfirmed(BookingConfirmedEvent event) {
        notificationService.bookingConfirmed(event);
    }

    @KafkaListener(topics = Topics.BOOKING_CANCELLED)
    public void onCancelled(BookingCancelledEvent event) {
        notificationService.bookingCancelled(event);
    }
}
