package com.ticketflow.booking.messaging;

import com.ticketflow.booking.domain.CancelReason;
import com.ticketflow.booking.service.BookingLifecycleService;
import com.ticketflow.common.events.PaymentFailedEvent;
import com.ticketflow.common.events.PaymentSucceededEvent;
import com.ticketflow.common.kafka.Topics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Drives the booking state machine from payment results.
 * <ul>
 *   <li>Duplicate message: the booking is already CONFIRMED/CANCELLED, so it is a no-op.</li>
 *   <li>Optimistic-lock conflict (the sweeper touched the same booking): the exception
 *       propagates, the error handler retries, and the retry sees the final state.</li>
 *   <li>DB down: retried with backoff, then parked in payment.succeeded.DLT for replay.</li>
 * </ul>
 */
@Component
public class PaymentEventsListener {

    private static final Logger log = LoggerFactory.getLogger(PaymentEventsListener.class);

    private final BookingLifecycleService lifecycle;

    public PaymentEventsListener(BookingLifecycleService lifecycle) {
        this.lifecycle = lifecycle;
    }

    @KafkaListener(topics = Topics.PAYMENT_SUCCEEDED)
    public void onPaymentSucceeded(PaymentSucceededEvent event) {
        BookingLifecycleService.Outcome outcome = lifecycle.confirm(event.bookingId());
        log.info("payment.succeeded booking={} -> {}", event.bookingId(), outcome);
    }

    @KafkaListener(topics = Topics.PAYMENT_FAILED)
    public void onPaymentFailed(PaymentFailedEvent event) {
        BookingLifecycleService.Outcome outcome = lifecycle.cancel(event.bookingId(), CancelReason.PAYMENT_FAILED);
        log.info("payment.failed booking={} reason={} -> {}", event.bookingId(), event.reason(), outcome);
    }
}
