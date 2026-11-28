package com.ticketflow.booking.lock;

import java.util.List;

/**
 * Outcome of trying to lock a set of seats.
 *
 * @param acquired     true if we hold every seat (or Redis was down and we fell back to the DB)
 * @param takenSeatIds seats someone else holds (empty when acquired)
 * @param degraded     true if Redis was unavailable and the DB unique index is the only guard
 */
public record LockResult(boolean acquired, List<Long> takenSeatIds, boolean degraded) {

    public static LockResult success() {
        return new LockResult(true, List.of(), false);
    }

    public static LockResult taken(List<Long> seatIds) {
        return new LockResult(false, seatIds, false);
    }

    public static LockResult redisUnavailable() {
        return new LockResult(true, List.of(), true);
    }
}
