package com.ticketflow.booking.service;

import com.ticketflow.booking.domain.CancelReason;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

/**
 * Business metrics for the Grafana dashboard. ticketflow_bookings_total{outcome} gives
 * "bookings per second" with rate(); the hold timer gives p50/p95/p99 hold latency.
 */
@Component
public class BookingMetrics {

    private final MeterRegistry registry;
    private final Timer holdTimer;

    public BookingMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.holdTimer = Timer.builder("ticketflow.booking.hold")
                .description("Time to hold seats (lock + DB insert + outbox), successful or not")
                .publishPercentileHistogram()
                .register(registry);
    }

    public Timer holdTimer() {
        return holdTimer;
    }

    public void held() {
        outcome("held", "none");
    }

    public void seatUnavailable() {
        outcome("seat_unavailable", "none");
    }

    public void confirmed() {
        outcome("confirmed", "none");
    }

    public void cancelled(CancelReason reason) {
        outcome("cancelled", reason.name());
    }

    public void latePayment() {
        Counter.builder("ticketflow.bookings.late.payments")
                .description("Payment succeeded after the booking was already cancelled (refund needed)")
                .register(registry).increment();
    }

    private void outcome(String outcome, String reason) {
        Counter.builder("ticketflow.bookings")
                .description("Booking state changes by outcome")
                .tag("outcome", outcome)
                .tag("reason", reason)
                .register(registry)
                .increment();
    }
}
