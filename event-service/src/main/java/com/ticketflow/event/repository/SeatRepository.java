package com.ticketflow.event.repository;

import com.ticketflow.event.domain.Seat;
import com.ticketflow.event.dto.Views.SectionView;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.util.List;

public interface SeatRepository extends JpaRepository<Seat, Long> {

    /**
     * Creates a whole section in one statement. Saving 5,000 entities one by one would mean
     * 5,000 round trips; generate_series does it inside Postgres in milliseconds.
     */
    @Modifying
    @Query(value = """
            INSERT INTO seats (venue_id, section, seat_row, seat_number)
            SELECT :venueId, :section, r, n
            FROM generate_series(1, :rows) AS r, generate_series(1, :seatsPerRow) AS n
            """, nativeQuery = true)
    int createSection(long venueId, String section, int rows, int seatsPerRow);

    @Query("""
            select new com.ticketflow.event.dto.Views$SectionView(s.section, count(s))
            from Seat s where s.venueId = :venueId
            group by s.section order by s.section
            """)
    List<SectionView> countBySection(long venueId);
}
