package com.ticketflow.event.repository;

import com.ticketflow.event.domain.Event;
import com.ticketflow.event.domain.EventCategory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.Optional;

public interface EventRepository extends JpaRepository<Event, Long> {

    // @EntityGraph fetches the venue in the same query: 1 query per page instead of 1 + N.
    @EntityGraph(attributePaths = "venue")
    Page<Event> findByStartsAtAfter(Instant after, Pageable pageable);

    @EntityGraph(attributePaths = "venue")
    Page<Event> findByCategoryAndStartsAtAfter(EventCategory category, Instant after, Pageable pageable);

    @EntityGraph(attributePaths = "venue")
    Optional<Event> findWithVenueById(Long id);
}
