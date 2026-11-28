package com.ticketflow.payment.web;

import com.ticketflow.common.web.ApiException;
import com.ticketflow.payment.domain.Payment;
import com.ticketflow.payment.domain.PaymentStatus;
import com.ticketflow.payment.repository.PaymentRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.UUID;

/** Internal, read-only: look up a booking's payment (support tooling, tests). Not routed by the gateway. */
@RestController
@RequestMapping("/internal/payments")
public class PaymentController {

    private final PaymentRepository paymentRepository;

    public PaymentController(PaymentRepository paymentRepository) {
        this.paymentRepository = paymentRepository;
    }

    @GetMapping("/booking/{bookingId}")
    public PaymentView byBooking(@PathVariable UUID bookingId) {
        Payment p = paymentRepository.findByBookingId(bookingId)
                .orElseThrow(() -> ApiException.notFound("Payment for booking", bookingId));
        return new PaymentView(p.getId(), p.getBookingId(), p.getIdempotencyKey(), p.getAmountCents(),
                p.getStatus(), p.getFailureReason(), p.getAttempts(), p.getCreatedAt(), p.getUpdatedAt());
    }

    public record PaymentView(UUID id, UUID bookingId, String idempotencyKey, long amountCents, PaymentStatus status,
                              String failureReason, int attempts, Instant createdAt, Instant updatedAt) {
    }
}
