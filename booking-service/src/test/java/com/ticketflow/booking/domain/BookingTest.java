package com.ticketflow.booking.domain;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BookingTest {

    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");

    private static Booking pendingBooking() {
        Map<Long, Long> seats = new LinkedHashMap<>();
        seats.put(7L, 15000L);
        seats.put(3L, 10000L);
        return Booking.hold(UUID.randomUUID(), "alice", 1L, seats, NOW, NOW.plus(Duration.ofMinutes(5)));
    }

    @Test
    void newBookingIsPendingWithTotalAndSortedSeats() {
        Booking booking = pendingBooking();

        assertThat(booking.getStatus()).isEqualTo(BookingStatus.PENDING);
        assertThat(booking.getAmountCents()).isEqualTo(25000L);
        assertThat(booking.getSeatIds()).containsExactly(3L, 7L);
        assertThat(booking.getSeats()).allMatch(s -> s.getStatus() == BookingStatus.PENDING);
    }

    @Test
    void confirmMovesBookingAndSeatsToConfirmed() {
        Booking booking = pendingBooking();

        booking.confirm(NOW.plusSeconds(30));

        assertThat(booking.getStatus()).isEqualTo(BookingStatus.CONFIRMED);
        assertThat(booking.getSeats()).allMatch(s -> s.getStatus() == BookingStatus.CONFIRMED);
        assertThat(booking.getUpdatedAt()).isEqualTo(NOW.plusSeconds(30));
    }

    @Test
    void cancelRecordsReasonAndFreesSeatsForTheUniqueIndex() {
        Booking booking = pendingBooking();

        booking.cancel(CancelReason.PAYMENT_FAILED, NOW);

        assertThat(booking.getStatus()).isEqualTo(BookingStatus.CANCELLED);
        assertThat(booking.getCancelReason()).isEqualTo(CancelReason.PAYMENT_FAILED);
        // CANCELLED seats are outside the partial unique index, so they can be sold again.
        assertThat(booking.getSeats()).allMatch(s -> !s.getStatus().isActive());
    }

    @Test
    void terminalStatesCannotChange() {
        Booking confirmed = pendingBooking();
        confirmed.confirm(NOW);
        assertThatThrownBy(() -> confirmed.cancel(CancelReason.HOLD_EXPIRED, NOW))
                .isInstanceOf(IllegalTransitionException.class);

        Booking cancelled = pendingBooking();
        cancelled.cancel(CancelReason.HOLD_EXPIRED, NOW);
        // A late payment must never resurrect a cancelled booking.
        assertThatThrownBy(() -> cancelled.confirm(NOW)).isInstanceOf(IllegalTransitionException.class);
    }

    @Test
    void holdExpiresExactlyAtExpiryTime() {
        Booking booking = pendingBooking();

        assertThat(booking.isHoldExpired(NOW.plus(Duration.ofMinutes(5)).minusMillis(1))).isFalse();
        assertThat(booking.isHoldExpired(NOW.plus(Duration.ofMinutes(5)))).isTrue();
    }

    @Test
    void bookingNeedsAtLeastOneSeat() {
        assertThatThrownBy(() -> Booking.hold(UUID.randomUUID(), "alice", 1L, Map.of(), NOW, NOW))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
