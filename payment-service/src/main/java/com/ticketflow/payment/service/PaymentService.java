package com.ticketflow.payment.service;

import com.ticketflow.common.events.BookingCancelledEvent;
import com.ticketflow.common.events.BookingCreatedEvent;
import com.ticketflow.common.events.PaymentFailedEvent;
import com.ticketflow.common.events.PaymentSucceededEvent;
import com.ticketflow.common.kafka.Topics;
import com.ticketflow.outbox.OutboxWriter;
import com.ticketflow.payment.domain.Payment;
import com.ticketflow.payment.domain.PaymentStatus;
import com.ticketflow.payment.gateway.PaymentGateway;
import com.ticketflow.payment.gateway.PaymentGateway.ChargeResult;
import com.ticketflow.payment.repository.PaymentRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

/**
 * Charges a booking exactly once, even though Kafka delivers booking.created AT LEAST once.
 *
 * <p>Three steps, and the slow network call is deliberately outside any transaction:
 * <ol>
 *   <li><b>claim</b> (tx): insert a PROCESSING row keyed by the idempotency key. A duplicate
 *       message finds a finished row and stops here, so it is never charged twice.</li>
 *   <li><b>charge</b> (no tx): call the gateway with the idempotency key. Holding a DB
 *       connection during a 2-second HTTP call would drain the pool under load.</li>
 *   <li><b>complete</b> (tx): record the result and write payment.succeeded/failed to the
 *       outbox in the same transaction.</li>
 * </ol>
 * If we crash between steps, the message is redelivered, the row is still PROCESSING, and
 * we call the gateway again with the same key, which returns the original result.
 */
@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final PaymentRepository paymentRepository;
    private final PaymentGateway gateway;
    private final OutboxWriter outboxWriter;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final MeterRegistry registry;

    public PaymentService(PaymentRepository paymentRepository, PaymentGateway gateway, OutboxWriter outboxWriter,
                          PlatformTransactionManager transactionManager, Clock clock, MeterRegistry registry) {
        this.paymentRepository = paymentRepository;
        this.gateway = gateway;
        this.outboxWriter = outboxWriter;
        this.tx = new TransactionTemplate(transactionManager);
        this.clock = clock;
        this.registry = registry;
    }

    public void processBookingCreated(BookingCreatedEvent event) {
        Payment payment = tx.execute(status -> claim(event));
        if (payment == null) {
            return; // duplicate message, or the booking was already cancelled
        }
        // May throw PaymentTimeoutException: the listener's error handler retries the message,
        // and the retry lands here again with the same idempotency key.
        ChargeResult result = gateway.charge(payment.getIdempotencyKey(), payment.getAmountCents());
        tx.executeWithoutResult(status -> complete(event.bookingId(), result));
    }

    private Payment claim(BookingCreatedEvent event) {
        Instant now = Instant.now(clock);
        Payment existing = paymentRepository.lockByBookingId(event.bookingId()).orElse(null);
        if (existing != null) {
            if (existing.getStatus().isFinal()) {
                // Either a redelivered message (payment already done) or a booking cancelled first.
                count(existing.getStatus() == PaymentStatus.CANCELLED ? "skipped_cancelled" : "duplicate");
                log.info("booking.created for booking {} skipped: payment already {}", event.bookingId(), existing.getStatus());
                return null;
            }
            existing.recordAttempt(now); // PROCESSING: previous attempt crashed or timed out
            return existing;
        }
        Payment payment = Payment.processing(event.bookingId(), event.amountCents(), now);
        payment.recordAttempt(now);
        // A concurrent duplicate would hit uq_payments_idempotency_key here. The exception
        // propagates, the message is retried, and the retry sees the existing row.
        return paymentRepository.saveAndFlush(payment);
    }

    private void complete(UUID bookingId, ChargeResult result) {
        Instant now = Instant.now(clock);
        Payment payment = paymentRepository.lockByBookingId(bookingId)
                .orElseThrow(() -> new IllegalStateException("Payment row vanished for booking " + bookingId));

        switch (payment.getStatus()) {
            case PROCESSING -> {
                // normal case, handled below
            }
            case SUCCEEDED, FAILED, REFUNDED -> {
                // A concurrent duplicate (e.g. two consumers during a rebalance) already recorded
                // the result for this key. Same key = same gateway result, so there is nothing to do.
                // (Refunding here would wrongly refund a valid payment.)
                count("duplicate");
                return;
            }
            case CANCELLED -> {
                // The booking was cancelled while we were charging; processBookingCancelled voided it.
                if (result.success()) {
                    gateway.refund(payment.getIdempotencyKey()); // idempotent: make sure the money goes back
                }
                log.info("Charge for booking {} finished after cancellation, not publishing", bookingId);
                return;
            }
        }

        UUID messageId = UUID.randomUUID();
        if (result.success()) {
            payment.succeed(now);
            outboxWriter.write(Topics.PAYMENT_SUCCEEDED, bookingId.toString(), messageId, payment.getId().toString(),
                    new PaymentSucceededEvent(messageId, now, payment.getId(), bookingId, payment.getAmountCents()));
            count("succeeded");
        } else {
            payment.fail(result.failureReason(), now);
            outboxWriter.write(Topics.PAYMENT_FAILED, bookingId.toString(), messageId, payment.getId().toString(),
                    new PaymentFailedEvent(messageId, now, payment.getId(), bookingId, payment.getAmountCents(),
                            result.failureReason()));
            count("failed");
        }
    }

    /**
     * The booking is gone (hold expired, user cancelled, or payment failed). Make sure we
     * keep no money for it. Row lock (FOR UPDATE) serialises this with complete().
     */
    public void processBookingCancelled(BookingCancelledEvent event) {
        tx.executeWithoutResult(status -> {
            Instant now = Instant.now(clock);
            Payment payment = paymentRepository.lockByBookingId(event.bookingId()).orElse(null);
            if (payment == null) {
                // Cancelled before booking.created reached us: leave a tombstone so we never charge.
                paymentRepository.saveAndFlush(Payment.cancelledBeforeCharge(event.bookingId(), now));
                count("cancelled_before_charge");
                return;
            }
            switch (payment.getStatus()) {
                case PROCESSING -> {
                    gateway.refund(payment.getIdempotencyKey()); // void the in-flight charge
                    payment.cancel("Booking cancelled: " + event.reason(), now);
                    count("voided");
                }
                case SUCCEEDED -> {
                    // Late payment: money arrived after the hold expired. Give it back.
                    gateway.refund(payment.getIdempotencyKey());
                    payment.refund("Booking cancelled: " + event.reason(), now);
                    count("refunded");
                    log.warn("Refunded booking {}: paid after it was cancelled ({})", event.bookingId(), event.reason());
                }
                case FAILED, REFUNDED, CANCELLED -> {
                    // nothing to give back
                }
            }
        });
    }

    private void count(String outcome) {
        Counter.builder("ticketflow.payments").tag("outcome", outcome).register(registry).increment();
    }
}
