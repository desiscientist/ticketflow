package com.ticketflow.payment.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "payments")
public class Payment {

    @Id
    private UUID id;

    @Column(name = "booking_id", nullable = false, updatable = false)
    private UUID bookingId;

    @Column(name = "idempotency_key", nullable = false, updatable = false)
    private String idempotencyKey;

    @Column(name = "amount_cents", nullable = false, updatable = false)
    private long amountCents;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private PaymentStatus status;

    @Column(name = "failure_reason")
    private String failureReason;

    @Column(nullable = false)
    private int attempts;

    @Version
    private Long version;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Payment() {
    }

    public static String idempotencyKeyFor(UUID bookingId) {
        return "pay-" + bookingId;
    }

    public static Payment processing(UUID bookingId, long amountCents, Instant now) {
        return create(bookingId, amountCents, PaymentStatus.PROCESSING, now);
    }

    /** booking.cancelled arrived first: remember it, so a late booking.created never charges. */
    public static Payment cancelledBeforeCharge(UUID bookingId, Instant now) {
        Payment p = create(bookingId, 0, PaymentStatus.CANCELLED, now);
        p.failureReason = "Booking cancelled before payment started";
        return p;
    }

    private static Payment create(UUID bookingId, long amountCents, PaymentStatus status, Instant now) {
        Payment p = new Payment();
        p.id = UUID.randomUUID();
        p.bookingId = bookingId;
        p.idempotencyKey = idempotencyKeyFor(bookingId);
        p.amountCents = amountCents;
        p.status = status;
        p.createdAt = now;
        p.updatedAt = now;
        return p;
    }

    public void recordAttempt(Instant now) {
        attempts++;
        updatedAt = now;
    }

    public void succeed(Instant now) {
        requireProcessing();
        status = PaymentStatus.SUCCEEDED;
        updatedAt = now;
    }

    public void fail(String reason, Instant now) {
        requireProcessing();
        status = PaymentStatus.FAILED;
        failureReason = reason;
        updatedAt = now;
    }

    public void cancel(String reason, Instant now) {
        requireProcessing();
        status = PaymentStatus.CANCELLED;
        failureReason = reason;
        updatedAt = now;
    }

    public void refund(String reason, Instant now) {
        if (status != PaymentStatus.SUCCEEDED) {
            throw new IllegalStateException("Only a SUCCEEDED payment can be refunded, was " + status);
        }
        status = PaymentStatus.REFUNDED;
        failureReason = reason;
        updatedAt = now;
    }

    private void requireProcessing() {
        if (status != PaymentStatus.PROCESSING) {
            throw new IllegalStateException("Payment " + id + " is " + status + ", expected PROCESSING");
        }
    }

    public UUID getId() {
        return id;
    }

    public UUID getBookingId() {
        return bookingId;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public long getAmountCents() {
        return amountCents;
    }

    public PaymentStatus getStatus() {
        return status;
    }

    public String getFailureReason() {
        return failureReason;
    }

    public int getAttempts() {
        return attempts;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
