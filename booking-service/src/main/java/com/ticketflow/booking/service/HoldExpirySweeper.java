package com.ticketflow.booking.service;

import com.ticketflow.booking.domain.CancelReason;
import com.ticketflow.booking.repository.BookingRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Cancels PENDING bookings whose hold has expired and puts their seats back on sale.
 *
 * <p>Why a sweeper instead of relying on the Redis TTL alone? The TTL frees the Redis
 * lock, but the DB row would stay PENDING, and the partial unique index would keep the
 * seat blocked. The sweeper fixes the source of truth (DB) and THEN releases Redis.
 *
 * <p>Safe with many instances: each booking is cancelled in its own transaction with
 * optimistic locking. If two instances (or a payment) race on one booking, one wins and
 * the others get an OptimisticLockingFailureException, which we skip.
 */
@Component
public class HoldExpirySweeper {

    private static final Logger log = LoggerFactory.getLogger(HoldExpirySweeper.class);

    private final BookingRepository bookingRepository;
    private final BookingLifecycleService lifecycle;
    private final Clock clock;
    private final int batchSize;

    public HoldExpirySweeper(BookingRepository bookingRepository, BookingLifecycleService lifecycle, Clock clock,
                             @Value("${ticketflow.booking.expiry-batch-size:200}") int batchSize) {
        this.bookingRepository = bookingRepository;
        this.lifecycle = lifecycle;
        this.clock = clock;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${ticketflow.booking.expiry-sweep-interval-ms:5000}", initialDelay = 5000)
    public void cancelExpiredHolds() {
        List<UUID> expired = bookingRepository.findExpiredHoldIds(Instant.now(clock), PageRequest.of(0, batchSize));
        int cancelled = 0;
        for (UUID bookingId : expired) {
            try {
                if (lifecycle.cancel(bookingId, CancelReason.HOLD_EXPIRED) == BookingLifecycleService.Outcome.CHANGED) {
                    cancelled++;
                }
            } catch (OptimisticLockingFailureException e) {
                log.debug("Booking {} changed concurrently (probably just paid); skipping", bookingId);
            } catch (RuntimeException e) {
                log.warn("Could not expire booking {}: {}", bookingId, e.toString());
            }
        }
        if (cancelled > 0) {
            log.info("Expired {} holds", cancelled);
        }
    }
}
