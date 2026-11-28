package com.ticketflow.event;

import com.ticketflow.event.dto.Views.Availability;
import com.ticketflow.event.dto.Views.SeatView;
import com.ticketflow.event.service.EventService;
import com.ticketflow.event.service.SeatStatusService;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import jakarta.persistence.EntityManagerFactory;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Seed data, last-writer-wins seat updates and cache invalidation against real Postgres + Redis.
 */
@SpringBootTest
class SeatStatusAndCacheIT {

    private static final boolean LOCAL = Boolean.getBoolean("it.local");
    static final PostgreSQLContainer<?> POSTGRES;
    static final GenericContainer<?> REDIS;

    static {
        if (LOCAL) {
            POSTGRES = null;
            REDIS = null;
        } else {
            POSTGRES = new PostgreSQLContainer<>(DockerImageName.parse("postgres:17-alpine"));
            REDIS = new GenericContainer<>(DockerImageName.parse("redis:8.2-alpine")).withExposedPorts(6379);
            POSTGRES.start();
            REDIS.start();
        }
    }

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        if (LOCAL) {
            registry.add("spring.datasource.url", () -> "jdbc:postgresql://localhost:5433/event_it");
            registry.add("spring.data.redis.database", () -> 1);
        } else {
            registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
            registry.add("spring.datasource.username", POSTGRES::getUsername);
            registry.add("spring.datasource.password", POSTGRES::getPassword);
            registry.add("spring.data.redis.host", REDIS::getHost);
            registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        }
        registry.add("spring.kafka.listener.auto-startup", () -> false);
        registry.add("spring.kafka.admin.auto-create", () -> false);
    }

    private static final long EVENT = 1L;

    @Autowired EventService eventService;
    @Autowired SeatStatusService seatStatusService;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired EntityManagerFactory entityManagerFactory;

    @BeforeEach
    void reset() {
        jdbc.update("UPDATE event_seats SET status = 'AVAILABLE', booking_id = NULL, status_updated_at = 'epoch'");
        try (var connection = redis.getConnectionFactory().getConnection()) {
            connection.serverCommands().flushDb();
        }
    }

    private String statusOf(long seatId) {
        return eventService.seatMap(EVENT).seats().stream()
                .filter(s -> s.seatId() == seatId).map(s -> s.status().name()).findFirst().orElseThrow();
    }

    @Test
    void seedMigrationCreatesAVenueWith5000Seats() {
        Availability availability = eventService.availability(EVENT);

        assertThat(availability.total()).isEqualTo(5000);
        assertThat(availability.available()).isEqualTo(5000);
        assertThat(availability.sections()).hasSize(5);
        assertThat(eventService.catalog(EVENT).seats()).hasSize(5000);
    }

    @Test
    void lateOldMessagesNeverOverwriteNewerStatus() {
        UUID booking = UUID.randomUUID();
        Instant t1 = Instant.parse("2026-12-01T10:00:01Z");
        Instant t2 = t1.plusSeconds(1);
        Instant t3 = t1.plusSeconds(2);

        seatStatusService.markHeld(EVENT, List.of(1L), booking, t2);
        assertThat(seatStatusService.markAvailable(EVENT, List.of(1L), t1)).as("older cancel ignored").isZero();
        assertThat(statusOf(1)).isEqualTo("HELD");

        seatStatusService.markBooked(EVENT, List.of(1L), booking, t3);
        assertThat(seatStatusService.markHeld(EVENT, List.of(1L), booking, t2)).as("duplicate/old hold ignored").isZero();
        assertThat(statusOf(1)).isEqualTo("BOOKED");
    }

    @Test
    void cacheServesRepeatReadsAndIsInvalidatedWhenSeatsChange() {
        Statistics stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();

        Availability first = eventService.availability(EVENT);
        long statementsAfterFirstRead = stats.getPrepareStatementCount();
        for (int i = 0; i < 50; i++) {
            eventService.availability(EVENT);
        }
        assertThat(stats.getPrepareStatementCount()).as("50 cached reads ran no SQL").isEqualTo(statementsAfterFirstRead);
        assertThat(redis.hasKey("ticketflow:availability::" + EVENT)).isTrue();

        seatStatusService.markHeld(EVENT, List.of(2L, 3L), UUID.randomUUID(), Instant.now());

        assertThat(redis.hasKey("ticketflow:availability::" + EVENT)).as("evicted after commit").isFalse();
        Availability fresh = eventService.availability(EVENT);
        assertThat(fresh.held()).isEqualTo(first.held() + 2);
        assertThat(fresh.available()).isEqualTo(first.available() - 2);
        SeatView seat2 = eventService.seatMap(EVENT).seats().stream().filter(s -> s.seatId() == 2L).findFirst().orElseThrow();
        assertThat(seat2.status().name()).isEqualTo("HELD");
    }
}
