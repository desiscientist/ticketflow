package com.ticketflow.booking.service;

import com.ticketflow.booking.domain.Booking;
import com.ticketflow.booking.domain.BookingStatus;
import com.ticketflow.booking.domain.CancelReason;
import com.ticketflow.booking.lock.SeatLockService;
import com.ticketflow.booking.repository.BookingRepository;
import com.ticketflow.common.events.BookingCancelledEvent;
import com.ticketflow.common.events.BookingConfirmedEvent;
import com.ticketflow.common.kafka.Topics;
import com.ticketflow.outbox.OutboxWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * PENDING -> CONFIRMED / CANCELLED transitions. Every method is <b>idempotent</b>: called
 * twice (a duplicate Kafka message, the sweeper racing a payment), the second call sees
 * the booking already in a terminal state and does nothing.
 *
 * <p>Two writers racing on the same booking (payment-succeeded vs. hold-expired) are
 * resolved by the @Version column: the slower one gets an OptimisticLockingFailureException.
 * Kafka listeners let it propagate (the error handler retries and then sees the final
 * state); the sweeper just skips the booking.
 *
 * <p>Redis lock changes run AFTER COMMIT: if we released the locks first and the
 * transaction then rolled back, the seats would be free in Redis but still taken in the DB.
 */
@Service
public class BookingLifecycleService {

    private static final Logger log = LoggerFactory.getLogger(BookingLifecycleService.class);

    public enum Outcome { CHANGED, ALREADY_DONE, NOT_FOUND, TOO_LATE }

    private final BookingRepository bookingRepository;
    private final OutboxWriter outboxWriter;
    private final SeatLockService seatLockService;
    private final BookingMetrics metrics;
    private final Clock clock;

    public BookingLifecycleService(BookingRepository bookingRepository, OutboxWriter outboxWriter,
                                   SeatLockService seatLockService, BookingMetrics metrics, Clock clock) {
        this.bookingRepository = bookingRepository;
        this.outboxWriter = outboxWriter;
        this.seatLockService = seatLockService;
        this.metrics = metrics;
        this.clock = clock;
    }

    /** Payment succeeded. */
    @Transactional
    public Outcome confirm(UUID bookingId) {
        Booking booking = bookingRepository.findWithSeatsById(bookingId).orElse(null);
        if (booking == null) {
            log.warn("Payment succeeded for unknown booking {}", bookingId);
            return Outcome.NOT_FOUND;
        }
        switch (booking.getStatus()) {
            case CONFIRMED -> {
                return Outcome.ALREADY_DONE; // duplicate message
            }
            case CANCELLED -> {
                // The hold expired (or the user cancelled) before the money arrived. We must
                // NOT confirm: the seats may already be someone else's. payment-service sees
                // booking.cancelled and refunds.
                log.warn("Late payment for booking {} (already CANCELLED/{}); payment-service will refund",
                        bookingId, booking.getCancelReason());
                metrics.latePayment();
                return Outcome.TOO_LATE;
            }
            case PENDING -> {
                // A payment that completes during the grace window is still honoured: the seats
                // are still ours (the DB row is PENDING and the unique index blocks everyone else).
            }
        }

        Instant now = Instant.now(clock);
        booking.confirm(now);
        UUID messageId = UUID.randomUUID();
        outboxWriter.write(Topics.BOOKING_CONFIRMED, bookingId.toString(), messageId, bookingId.toString(),
                new BookingConfirmedEvent(messageId, now, bookingId, booking.getUserId(),
                        booking.getEventId(), booking.getSeatIds(), booking.getAmountCents()));
        afterCommit(() -> seatLockService.markSold(booking.getEventId(), booking.getSeatIds(), bookingId));
        metrics.confirmed();
        return Outcome.CHANGED;
    }

    /** Payment failed, the hold expired, or the user cancelled. */
    @Transactional
    public Outcome cancel(UUID bookingId, CancelReason reason) {
        Booking booking = bookingRepository.findWithSeatsById(bookingId).orElse(null);
        if (booking == null) {
            return Outcome.NOT_FOUND;
        }
        if (booking.getStatus() != BookingStatus.PENDING) {
            return Outcome.ALREADY_DONE;
        }
        Instant now = Instant.now(clock);
        if (reason == CancelReason.HOLD_EXPIRED && !booking.isHoldExpired(now)) {
            return Outcome.TOO_LATE; // not expired after all (clock skew between instances)
        }

        booking.cancel(reason, now);
        List<Long> seatIds = booking.getSeatIds();
        UUID messageId = UUID.randomUUID();
        outboxWriter.write(Topics.BOOKING_CANCELLED, bookingId.toString(), messageId, bookingId.toString(),
                new BookingCancelledEvent(messageId, now, bookingId, booking.getUserId(),
                        booking.getEventId(), seatIds, reason.name()));
        afterCommit(() -> seatLockService.release(booking.getEventId(), seatIds, bookingId));
        metrics.cancelled(reason);
        return Outcome.CHANGED;
    }

    private static void afterCommit(Runnable action) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }
}
