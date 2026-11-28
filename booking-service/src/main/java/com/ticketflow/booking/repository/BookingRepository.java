package com.ticketflow.booking.repository;

import com.ticketflow.booking.domain.Booking;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface BookingRepository extends JpaRepository<Booking, UUID> {

    @EntityGraph(attributePaths = "seats")
    Optional<Booking> findWithSeatsById(UUID id);

    @EntityGraph(attributePaths = "seats")
    Page<Booking> findByUserIdOrderByCreatedAtDesc(String userId, Pageable pageable);

    /** Uses the partial index ix_bookings_pending_expiry. */
    @Query("""
            select b.id from Booking b
            where b.status = com.ticketflow.booking.domain.BookingStatus.PENDING
              and b.holdExpiresAt <= :now
            order by b.holdExpiresAt
            """)
    List<UUID> findExpiredHoldIds(Instant now, Pageable limit);
}
