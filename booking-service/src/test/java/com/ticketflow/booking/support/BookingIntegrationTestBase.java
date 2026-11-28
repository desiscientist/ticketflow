package com.ticketflow.booking.support;

import com.ticketflow.booking.catalog.EventCatalog;
import com.ticketflow.booking.catalog.EventCatalogClient;
import com.ticketflow.booking.catalog.EventCatalogClient.CachedCatalog;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.List;
import java.util.stream.LongStream;

import static org.mockito.Mockito.when;

/**
 * Real Postgres + real Redis, everything else in-process.
 *
 * <p>Containers are started ONCE per JVM (static block, "singleton container" pattern) and
 * shared by every IT class, so the suite pays the Docker start-up cost only once.
 *
 * <p>With -Dit.local=true the tests use an already-running Postgres (database booking_it)
 * and Redis (logical database 1) instead, which is handy when Docker is unavailable.
 *
 * <p>Kafka is switched off here: the relay is disabled (tests assert on the outbox table
 * directly) and listeners do not start. OutboxKafkaIT covers the Kafka side.
 */
@SpringBootTest
@Import(BookingIntegrationTestBase.ClockConfig.class)
public abstract class BookingIntegrationTestBase {

    protected static final boolean LOCAL = Boolean.getBoolean("it.local");
    protected static final long EVENT_ID = 4242L;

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
            registry.add("spring.datasource.url", () -> "jdbc:postgresql://localhost:5433/booking_it");
            registry.add("spring.datasource.username", () -> "ticketflow");
            registry.add("spring.datasource.password", () -> "ticketflow");
            registry.add("spring.data.redis.host", () -> "localhost");
            registry.add("spring.data.redis.port", () -> 6379);
            registry.add("spring.data.redis.database", () -> 1);
        } else {
            registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
            registry.add("spring.datasource.username", POSTGRES::getUsername);
            registry.add("spring.datasource.password", POSTGRES::getPassword);
            registry.add("spring.data.redis.host", REDIS::getHost);
            registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        }
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> 50);
        registry.add("spring.datasource.hikari.connection-timeout", () -> 20000);
        registry.add("spring.kafka.listener.auto-startup", () -> false);
        registry.add("spring.kafka.admin.auto-create", () -> false);
        registry.add("ticketflow.outbox.relay-enabled", () -> false);
        registry.add("ticketflow.booking.expiry-sweep-interval-ms", () -> 3_600_000); // tests run the sweeper by hand
    }

    @MockitoBean
    protected EventCatalogClient catalogClient;

    @Autowired
    protected JdbcTemplate jdbc;

    @Autowired
    protected StringRedisTemplate redis;

    @Autowired
    protected MutableClock clock;

    @BeforeEach
    void resetState() {
        jdbc.execute("TRUNCATE booking_seats, bookings, outbox_events");
        try (var connection = redis.getConnectionFactory().getConnection()) {
            connection.serverCommands().flushDb();
        }
        clock.reset();
        // Event 4242 has seats 1..100, each costing 10.00
        List<EventCatalog.Seat> seats = LongStream.rangeClosed(1, 100).mapToObj(id -> new EventCatalog.Seat(id, 1000L)).toList();
        EventCatalog catalog = new EventCatalog(EVENT_ID, "ON_SALE", clock.instant().plus(Duration.ofDays(30)), seats);
        when(catalogClient.get(EVENT_ID)).thenReturn(new CachedCatalog(catalog, catalog.priceBySeat()));
    }

    protected long activeBookingsForSeat(long seatId) {
        Long count = jdbc.queryForObject(
                "SELECT count(*) FROM booking_seats WHERE event_id = ? AND seat_id = ? AND status IN ('PENDING','CONFIRMED')",
                Long.class, EVENT_ID, seatId);
        return count == null ? 0 : count;
    }

    protected long outboxRows(String topic) {
        Long count = jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE topic = ?", Long.class, topic);
        return count == null ? 0 : count;
    }

    @TestConfiguration
    public static class ClockConfig {
        @Bean
        @Primary
        public MutableClock mutableClock() {
            return new MutableClock();
        }
    }
}
