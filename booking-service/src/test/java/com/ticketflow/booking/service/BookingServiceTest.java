package com.ticketflow.booking.service;

import com.ticketflow.booking.catalog.EventCatalog;
import com.ticketflow.booking.catalog.EventCatalogClient;
import com.ticketflow.booking.catalog.EventCatalogClient.CachedCatalog;
import com.ticketflow.booking.domain.Booking;
import com.ticketflow.booking.dto.BookingView;
import com.ticketflow.booking.dto.HoldSeatsRequest;
import com.ticketflow.booking.lock.LockResult;
import com.ticketflow.booking.lock.SeatLockService;
import com.ticketflow.booking.repository.BookingRepository;
import com.ticketflow.common.web.ApiException;
import com.ticketflow.outbox.OutboxWriter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The hold flow with every collaborator mocked: fast, no infrastructure. */
@ExtendWith(MockitoExtension.class)
class BookingServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");
    private static final long EVENT = 1L;

    @Mock BookingRepository bookingRepository;
    @Mock SeatLockService seatLockService;
    @Mock EventCatalogClient catalogClient;
    @Mock OutboxWriter outboxWriter;
    @Mock BookingLifecycleService lifecycle;

    private BookingService service;

    @BeforeEach
    void setUp() {
        service = new BookingService(bookingRepository, seatLockService, catalogClient, outboxWriter, lifecycle,
                new NoOpTransactionManager(), new BookingMetrics(new SimpleMeterRegistry()),
                Clock.fixed(NOW, ZoneOffset.UTC), Duration.ofMinutes(5), Duration.ofSeconds(60));
    }

    private void catalogWithSeats(String status, long... seatIds) {
        List<EventCatalog.Seat> seats = LongStream.of(seatIds).mapToObj(id -> new EventCatalog.Seat(id, 1000L)).toList();
        EventCatalog catalog = new EventCatalog(EVENT, status, NOW.plus(Duration.ofDays(10)), seats);
        when(catalogClient.get(EVENT)).thenReturn(new CachedCatalog(catalog, catalog.priceBySeat()));
    }

    @Test
    void holdsSeatsWhenLockIsAcquired() {
        catalogWithSeats("ON_SALE", 1, 2, 3);
        when(seatLockService.acquire(eq(EVENT), eq(List.of(1L, 2L)), any(), eq(Duration.ofMinutes(6))))
                .thenReturn(LockResult.success());
        when(bookingRepository.saveAndFlush(any(Booking.class))).thenAnswer(inv -> inv.getArgument(0));

        BookingView view = service.hold("alice", new HoldSeatsRequest(EVENT, List.of(2L, 1L)));

        assertThat(view.seatIds()).containsExactly(1L, 2L);
        assertThat(view.amountCents()).isEqualTo(2000L);
        assertThat(view.holdExpiresAt()).isEqualTo(NOW.plus(Duration.ofMinutes(5)));
        verify(outboxWriter).write(eq("booking.created"), eq(view.id().toString()), any(), anyString(), any());
    }

    @Test
    void contendedSeatIsRejectedWithoutTouchingTheDatabase() {
        catalogWithSeats("ON_SALE", 1, 2);
        when(seatLockService.acquire(anyLong(), any(), any(), any())).thenReturn(LockResult.taken(List.of(2L)));

        assertThatThrownBy(() -> service.hold("bob", new HoldSeatsRequest(EVENT, List.of(1L, 2L))))
                .isInstanceOf(SeatUnavailableException.class)
                .satisfies(e -> assertThat(((ApiException) e).getDetails()).containsEntry("seatIds", List.of(2L)));

        verify(bookingRepository, never()).saveAndFlush(any());
        verify(outboxWriter, never()).write(any(), any(), any(), any(), any());
    }

    @Test
    void databaseUniqueViolationReleasesLocksAndReportsConflict() {
        catalogWithSeats("ON_SALE", 5);
        when(seatLockService.acquire(anyLong(), any(), any(), any())).thenReturn(LockResult.redisUnavailable());
        when(bookingRepository.saveAndFlush(any(Booking.class))).thenThrow(new DataIntegrityViolationException(
                "duplicate key value violates unique constraint \"ux_booking_seats_active\""));

        assertThatThrownBy(() -> service.hold("carol", new HoldSeatsRequest(EVENT, List.of(5L))))
                .isInstanceOf(SeatUnavailableException.class);

        verify(seatLockService).release(eq(EVENT), eq(List.of(5L)), any(UUID.class));
    }

    @Test
    void unexpectedDatabaseErrorStillReleasesLocks() {
        catalogWithSeats("ON_SALE", 5);
        when(seatLockService.acquire(anyLong(), any(), any(), any())).thenReturn(LockResult.success());
        when(bookingRepository.saveAndFlush(any(Booking.class))).thenThrow(new IllegalStateException("DB down"));

        assertThatThrownBy(() -> service.hold("carol", new HoldSeatsRequest(EVENT, List.of(5L))))
                .isInstanceOf(IllegalStateException.class);

        verify(seatLockService).release(eq(EVENT), eq(List.of(5L)), any(UUID.class));
    }

    @Test
    void unknownSeatsAreRejectedBeforeLocking() {
        catalogWithSeats("ON_SALE", 1, 2);

        assertThatThrownBy(() -> service.hold("dave", new HoldSeatsRequest(EVENT, List.of(1L, 99L))))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("[99]");

        verify(seatLockService, never()).acquire(anyLong(), any(), any(), any());
    }

    @Test
    void duplicateSeatIdsAreRejected() {
        assertThatThrownBy(() -> service.hold("dave", new HoldSeatsRequest(EVENT, List.of(4L, 4L))))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("twice");
    }

    @Test
    void eventNotOnSaleIsRejected() {
        catalogWithSeats("CANCELLED", 1);

        assertThatThrownBy(() -> service.hold("dave", new HoldSeatsRequest(EVENT, List.of(1L))))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).getCode()).isEqualTo("EVENT_NOT_ON_SALE");
    }

    /** Runs the TransactionTemplate callback directly: we are testing flow, not transactions. */
    static class NoOpTransactionManager extends AbstractPlatformTransactionManager {
        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, org.springframework.transaction.TransactionDefinition definition) {
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
        }
    }
}
