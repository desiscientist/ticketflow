package com.ticketflow.booking;

import com.ticketflow.booking.domain.Booking;
import com.ticketflow.booking.domain.BookingStatus;
import com.ticketflow.booking.domain.CancelReason;
import com.ticketflow.booking.dto.BookingView;
import com.ticketflow.booking.dto.HoldSeatsRequest;
import com.ticketflow.booking.repository.BookingRepository;
import com.ticketflow.booking.service.BookingLifecycleService;
import com.ticketflow.booking.service.BookingLifecycleService.Outcome;
import com.ticketflow.booking.service.BookingService;
import com.ticketflow.booking.service.HoldExpirySweeper;
import com.ticketflow.booking.service.SeatUnavailableException;
import com.ticketflow.booking.support.BookingIntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BookingLifecycleIT extends BookingIntegrationTestBase {

    @Autowired BookingService bookingService;
    @Autowired BookingLifecycleService lifecycle;
    @Autowired HoldExpirySweeper sweeper;
    @Autowired BookingRepository bookingRepository;
    @Autowired PlatformTransactionManager transactionManager;

    private UUID hold(String user, Long... seats) {
        BookingView view = bookingService.hold(user, new HoldSeatsRequest(EVENT_ID, List.of(seats)));
        assertThat(view.status()).isEqualTo(BookingStatus.PENDING);
        return view.id();
    }

    private Booking load(UUID id) {
        return bookingRepository.findWithSeatsById(id).orElseThrow();
    }

    private String lock(long seat) {
        return redis.opsForValue().get("seat-lock:{" + EVENT_ID + "}:" + seat);
    }

    @Test
    void paymentSuccessConfirmsAndKeepsSeatsLockedForever() {
        UUID id = hold("alice", 1L, 2L);

        assertThat(lifecycle.confirm(id)).isEqualTo(Outcome.CHANGED);

        assertThat(load(id).getStatus()).isEqualTo(BookingStatus.CONFIRMED);
        assertThat(outboxRows("booking.confirmed")).isEqualTo(1);
        assertThat(lock(1)).isEqualTo(id.toString());
        assertThat(redis.getExpire("seat-lock:{" + EVENT_ID + "}:1")).as("TTL removed (-1)").isEqualTo(-1L);
        assertThatThrownBy(() -> bookingService.hold("bob", new HoldSeatsRequest(EVENT_ID, List.of(2L))))
                .isInstanceOf(SeatUnavailableException.class);
    }

    @Test
    void duplicatePaymentMessagesAreNoOps() {
        UUID id = hold("alice", 3L);

        assertThat(lifecycle.confirm(id)).isEqualTo(Outcome.CHANGED);
        assertThat(lifecycle.confirm(id)).isEqualTo(Outcome.ALREADY_DONE);
        assertThat(lifecycle.cancel(id, CancelReason.PAYMENT_FAILED)).isEqualTo(Outcome.ALREADY_DONE);

        assertThat(load(id).getStatus()).isEqualTo(BookingStatus.CONFIRMED);
        assertThat(outboxRows("booking.confirmed")).isEqualTo(1);
        assertThat(outboxRows("booking.cancelled")).isZero();
    }

    @Test
    void paymentFailureCancelsAndPutsSeatsBackOnSale() {
        UUID id = hold("alice", 4L);

        assertThat(lifecycle.cancel(id, CancelReason.PAYMENT_FAILED)).isEqualTo(Outcome.CHANGED);

        assertThat(load(id).getStatus()).isEqualTo(BookingStatus.CANCELLED);
        assertThat(lock(4)).as("Redis lock released").isNull();
        assertThat(outboxRows("booking.cancelled")).isEqualTo(1);
        hold("bob", 4L); // seat is sellable again
    }

    @Test
    void latePaymentDoesNotResurrectACancelledBooking() {
        UUID id = hold("alice", 5L);
        lifecycle.cancel(id, CancelReason.USER_CANCELLED);
        UUID bobs = hold("bob", 5L);

        assertThat(lifecycle.confirm(id)).isEqualTo(Outcome.TOO_LATE);

        assertThat(load(id).getStatus()).isEqualTo(BookingStatus.CANCELLED);
        assertThat(load(bobs).getStatus()).isEqualTo(BookingStatus.PENDING);
        assertThat(activeBookingsForSeat(5)).isEqualTo(1);
    }

    @Test
    void expiredHoldsAreCancelledBySweeper() {
        UUID expiring = hold("alice", 6L);
        clock.advance(Duration.ofMinutes(3));
        UUID fresh = hold("bob", 9L);
        clock.advance(Duration.ofMinutes(2).plusSeconds(1)); // alice: 5m01s old, bob: 2m01s old

        sweeper.cancelExpiredHolds();

        assertThat(load(expiring).getStatus()).isEqualTo(BookingStatus.CANCELLED);
        assertThat(load(expiring).getCancelReason()).isEqualTo(CancelReason.HOLD_EXPIRED);
        assertThat(load(fresh).getStatus()).isEqualTo(BookingStatus.PENDING);
        assertThat(lock(6)).isNull();
        hold("carol", 6L);
    }

    @Test
    void optimisticLockingStopsTheSecondOfTwoConcurrentWriters() {
        UUID id = hold("alice", 10L);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        // Two "workers" read the same version (e.g. the payment listener and the sweeper)...
        Booking paymentWorkerCopy = tx.execute(s -> load(id));
        Booking sweeperCopy = tx.execute(s -> load(id));

        // ...the first one commits...
        tx.executeWithoutResult(s -> {
            paymentWorkerCopy.confirm(clock.instant());
            bookingRepository.save(paymentWorkerCopy);
        });

        // ...and the second one's UPDATE ... WHERE version = 0 matches no row.
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            sweeperCopy.cancel(CancelReason.HOLD_EXPIRED, clock.instant());
            bookingRepository.save(sweeperCopy);
        })).isInstanceOf(ObjectOptimisticLockingFailureException.class);

        assertThat(load(id).getStatus()).isEqualTo(BookingStatus.CONFIRMED);
        assertThat(load(id).getVersion()).isEqualTo(1L);
    }
}
