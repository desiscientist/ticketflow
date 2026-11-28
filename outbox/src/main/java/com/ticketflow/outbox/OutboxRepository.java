package com.ticketflow.outbox;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.List;

public interface OutboxRepository extends JpaRepository<OutboxEvent, Long> {

    /**
     * Claims the oldest unpublished rows. FOR UPDATE SKIP LOCKED means two relay instances
     * never pick the same row and never wait on each other: each takes a different batch.
     */
    @Query(value = """
            SELECT * FROM outbox_events
            WHERE published_at IS NULL
            ORDER BY id
            LIMIT :limit
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<OutboxEvent> lockNextBatch(int limit);

    @Query(value = "SELECT count(*) FROM outbox_events WHERE published_at IS NULL", nativeQuery = true)
    long countPending();

    @Modifying
    @Query(value = "DELETE FROM outbox_events WHERE published_at IS NOT NULL AND published_at < :before",
            nativeQuery = true)
    int deletePublishedBefore(Instant before);
}
