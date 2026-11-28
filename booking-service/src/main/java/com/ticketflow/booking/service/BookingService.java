package com.ticketflow.booking.service;

import com.ticketflow.booking.catalog.EventCatalogClient;
import com.ticketflow.booking.catalog.EventCatalogClient.CachedCatalog;
import com.ticketflow.booking.domain.Booking;
import com.ticketflow.booking.domain.CancelReason;
import com.ticketflow.booking.dto.BookingView;
import com.ticketflow.booking.dto.HoldSeatsRequest;
import com.ticketflow.booking.lock.LockResult;
import com.ticketflow.booking.lock.SeatLockService;
import com.ticketflow.booking.repository.BookingRepository;
import com.ticketflow.common.events.BookingCreatedEvent;
import com.ticketflow.common.kafka.Topics;
import com.ticketflow.common.web.ApiException;
import com.ticketflow.outbox.OutboxWriter;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Seat holding: the hot path of a flash sale.
 *
 * <p>Order of operations in {@link #hold}, and why:
 * <ol>
 *   <li><b>Validate against the cached catalog</b>: no I/O for the common case.</li>
 *   <li><b>Lock in Redis first</b>: losers are rejected in ~1 ms without touching Postgres.
 *       1,000 users racing for one seat produce 1 DB insert, not 1,000.</li>
 *   <li><b>One DB transaction</b>: booking + seats + outbox row. All or nothing.</li>
 *   <li><b>On any DB failure, release the locks</b> (compare-and-delete, so we never free
 *       someone else's lock).</li>
 * </ol>
 * The transaction is deliberately NOT around the Redis call: holding a DB connection while
 * waiting on Redis would exhaust the pool under load.
 */
@Service
public class BookingService {

    private static final Logger log = LoggerFactory.getLogger(BookingService.class);
    private static final String ACTIVE_SEAT_INDEX = "ux_booking_seats_active";

    private final BookingRepository bookingRepository;
    private final SeatLockService seatLockService;
    private final EventCatalogClient catalogClient;
    private final OutboxWriter outboxWriter;
    private final BookingLifecycleService lifecycle;
    private final TransactionTemplate tx;
    private final BookingMetrics metrics;
    private final Clock clock;
    private final Duration holdDuration;
    private final Duration lockGrace;

    public BookingService(BookingRepository bookingRepository, SeatLockService seatLockService,
                          EventCatalogClient catalogClient, OutboxWriter outboxWriter,
                          BookingLifecycleService lifecycle, PlatformTransactionManager transactionManager,
                          BookingMetrics metrics, Clock clock,
                          @Value("${ticketflow.booking.hold-duration:5m}") Duration holdDuration,
                          @Value("${ticketflow.booking.lock-grace:60s}") Duration lockGrace) {
        this.bookingRepository = bookingRepository;
        this.seatLockService = seatLockService;
        this.catalogClient = catalogClient;
        this.outboxWriter = outboxWriter;
        this.lifecycle = lifecycle;
        this.tx = new TransactionTemplate(transactionManager);
        this.metrics = metrics;
        this.clock = clock;
        this.holdDuration = holdDuration;
        this.lockGrace = lockGrace;
    }

    public BookingView hold(String userId, HoldSeatsRequest request) {
        Timer.Sample sample = Timer.start();
        try {
            return doHold(userId, request);
        } finally {
            sample.stop(metrics.holdTimer());
        }
    }

    private BookingView doHold(String userId, HoldSeatsRequest request) {
        long eventId = request.eventId();
        // Sorted + de-duplicated: deterministic key order, and [5, 5] cannot sneak through as two seats.
        List<Long> seatIds = new ArrayList<>(new TreeSet<>(request.seatIds()));
        if (seatIds.size() != request.seatIds().size()) {
            throw ApiException.badRequest("DUPLICATE_SEATS", "The same seat was requested twice");
        }

        CachedCatalog catalog = catalogClient.get(eventId);
        if (!catalog.catalog().isOnSale()) {
            throw ApiException.conflict("EVENT_NOT_ON_SALE", "Event " + eventId + " is not on sale");
        }
        Instant now = Instant.now(clock);
        if (catalog.catalog().startsAt() != null && !catalog.catalog().startsAt().isAfter(now)) {
            throw ApiException.conflict("EVENT_STARTED", "Event " + eventId + " has already started");
        }
        Map<Long, Long> seatPrices = new LinkedHashMap<>();
        List<Long> unknown = new ArrayList<>();
        for (Long seatId : seatIds) {
            Long price = catalog.priceBySeat().get(seatId);
            if (price == null) {
                unknown.add(seatId);
            } else {
                seatPrices.put(seatId, price);
            }
        }
        if (!unknown.isEmpty()) {
            throw ApiException.badRequest("UNKNOWN_SEATS", "Seats " + unknown + " do not exist for event " + eventId);
        }

        UUID bookingId = UUID.randomUUID();
        // The lock outlives the hold by a grace period. The sweeper cancels the booking and
        // releases the lock explicitly; the TTL only matters if this instance dies.
        LockResult lock = seatLockService.acquire(eventId, seatIds, bookingId, holdDuration.plus(lockGrace));
        if (!lock.acquired()) {
            metrics.seatUnavailable();
            throw new SeatUnavailableException(eventId, lock.takenSeatIds());
        }

        try {
            Booking booking = tx.execute(status -> {
                Booking b = Booking.hold(bookingId, userId, eventId, seatPrices, now, now.plus(holdDuration));
                // saveAndFlush: run the INSERTs now, so a unique violation surfaces here, not at commit.
                bookingRepository.saveAndFlush(b);
                UUID messageId = UUID.randomUUID();
                outboxWriter.write(Topics.BOOKING_CREATED, bookingId.toString(), messageId, bookingId.toString(),
                        new BookingCreatedEvent(messageId, now, bookingId, userId, eventId,
                                b.getSeatIds(), b.getAmountCents(), b.getHoldExpiresAt()));
                return b;
            });
            metrics.held();
            return BookingView.of(booking);
        } catch (DataIntegrityViolationException e) {
            seatLockService.release(eventId, seatIds, bookingId);
            if (isActiveSeatConflict(e)) {
                // Redis said yes but Postgres said no: Redis was down (degraded mode) or lost a
                // lock. The unique index just prevented a double booking.
                log.info("DB unique index rejected seats {} of event {} (redis degraded={})",
                        seatIds, eventId, lock.degraded());
                metrics.seatUnavailable();
                throw new SeatUnavailableException(eventId, seatIds);
            }
            throw e;
        } catch (RuntimeException e) {
            seatLockService.release(eventId, seatIds, bookingId);
            throw e;
        }
    }

    public BookingView get(String userId, UUID bookingId) {
        return BookingView.of(findOwned(userId, bookingId));
    }

    public Page<BookingView> list(String userId, int page, int size) {
        return bookingRepository.findByUserIdOrderByCreatedAtDesc(userId, PageRequest.of(page, size))
                .map(BookingView::of);
    }

    /** The user gives the seats back before paying. */
    public BookingView cancel(String userId, UUID bookingId) {
        findOwned(userId, bookingId);
        lifecycle.cancel(bookingId, CancelReason.USER_CANCELLED);
        return BookingView.of(findOwned(userId, bookingId));
    }

    /** 404 (not 403) for other users' bookings: don't even reveal that the id exists. */
    private Booking findOwned(String userId, UUID bookingId) {
        return bookingRepository.findWithSeatsById(bookingId)
                .filter(b -> b.getUserId().equals(userId))
                .orElseThrow(() -> ApiException.notFound("Booking", bookingId));
    }

    private static boolean isActiveSeatConflict(DataIntegrityViolationException e) {
        Throwable t = e;
        while (t != null) {
            if (t.getMessage() != null && t.getMessage().contains(ACTIVE_SEAT_INDEX)) {
                return true;
            }
            t = t.getCause();
        }
        return false;
    }
}
