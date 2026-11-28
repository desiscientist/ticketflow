package com.ticketflow.payment.domain;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PaymentTest {

    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");

    @Test
    void idempotencyKeyIsDerivedFromTheBooking() {
        UUID booking = UUID.randomUUID();
        Payment payment = Payment.processing(booking, 1000, NOW);

        assertThat(payment.getIdempotencyKey()).isEqualTo("pay-" + booking);
        assertThat(Payment.idempotencyKeyFor(booking)).isEqualTo(payment.getIdempotencyKey());
    }

    @Test
    void onlyProcessingPaymentsCanFinish() {
        Payment payment = Payment.processing(UUID.randomUUID(), 1000, NOW);
        payment.succeed(NOW);

        assertThatThrownBy(() -> payment.fail("late", NOW)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> payment.cancel("late", NOW)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void onlySucceededPaymentsCanBeRefunded() {
        Payment failed = Payment.processing(UUID.randomUUID(), 1000, NOW);
        failed.fail("Card declined", NOW);
        assertThatThrownBy(() -> failed.refund("x", NOW)).isInstanceOf(IllegalStateException.class);

        Payment paid = Payment.processing(UUID.randomUUID(), 1000, NOW);
        paid.succeed(NOW);
        paid.refund("Booking cancelled", NOW);
        assertThat(paid.getStatus()).isEqualTo(PaymentStatus.REFUNDED);
    }

    @Test
    void tombstoneIsAlreadyFinal() {
        Payment tombstone = Payment.cancelledBeforeCharge(UUID.randomUUID(), NOW);
        assertThat(tombstone.getStatus().isFinal()).isTrue();
    }
}
