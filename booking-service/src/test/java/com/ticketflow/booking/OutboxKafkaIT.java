package com.ticketflow.booking;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ticketflow.booking.catalog.EventCatalog;
import com.ticketflow.booking.catalog.EventCatalogClient;
import com.ticketflow.booking.catalog.EventCatalogClient.CachedCatalog;
import com.ticketflow.booking.dto.BookingView;
import com.ticketflow.booking.dto.HoldSeatsRequest;
import com.ticketflow.booking.service.BookingService;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * End to end through the outbox: a booking committed in Postgres shows up on the
 * booking.created topic, with the messageId header consumers use for de-duplication.
 */
@SpringBootTest
class OutboxKafkaIT {

    private static final boolean LOCAL = Boolean.getBoolean("it.local");
    private static final long EVENT_ID = 777L;

    static final PostgreSQLContainer<?> POSTGRES;
    static final GenericContainer<?> REDIS;
    static final KafkaContainer KAFKA;

    static {
        if (LOCAL) {
            POSTGRES = null;
            REDIS = null;
            KAFKA = null;
        } else {
            POSTGRES = new PostgreSQLContainer<>(DockerImageName.parse("postgres:17-alpine"));
            REDIS = new GenericContainer<>(DockerImageName.parse("redis:8.2-alpine")).withExposedPorts(6379);
            KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:4.1.2"));
            POSTGRES.start();
            REDIS.start();
            KAFKA.start();
        }
    }

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        if (LOCAL) {
            registry.add("spring.datasource.url", () -> "jdbc:postgresql://localhost:5433/booking_it");
            registry.add("spring.data.redis.database", () -> 1);
            registry.add("spring.kafka.bootstrap-servers", () -> "localhost:9092");
        } else {
            registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
            registry.add("spring.datasource.username", POSTGRES::getUsername);
            registry.add("spring.datasource.password", POSTGRES::getPassword);
            registry.add("spring.data.redis.host", REDIS::getHost);
            registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
            registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        }
        registry.add("spring.kafka.listener.auto-startup", () -> false);
    }

    @MockitoBean EventCatalogClient catalogClient;
    @Autowired BookingService bookingService;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;

    @Test
    void committedBookingIsPublishedToKafkaByTheRelay() throws Exception {
        List<EventCatalog.Seat> seats = LongStream.rangeClosed(1, 10).mapToObj(id -> new EventCatalog.Seat(id, 500L)).toList();
        EventCatalog catalog = new EventCatalog(EVENT_ID, "ON_SALE", Instant.now().plus(Duration.ofDays(1)), seats);
        when(catalogClient.get(EVENT_ID)).thenReturn(new CachedCatalog(catalog, catalog.priceBySeat()));
        jdbc.execute("DELETE FROM booking_seats WHERE event_id = " + EVENT_ID); // leftovers from earlier runs
        redis.delete("seat-lock:{" + EVENT_ID + "}:1");

        BookingView booking = bookingService.hold("kafka-user", new HoldSeatsRequest(EVENT_ID, List.of(1L)));
        String bookingId = booking.id().toString();

        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, LOCAL ? "localhost:9092" : KAFKA.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "outbox-it-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class))) {
            consumer.subscribe(List.of("booking.created"));

            ConsumerRecord<String, String> found = null;
            long deadline = System.currentTimeMillis() + 30_000;
            while (found == null && System.currentTimeMillis() < deadline) {
                for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(500))) {
                    if (bookingId.equals(record.key())) {
                        found = record;
                    }
                }
            }

            assertThat(found).as("booking.created message for %s", bookingId).isNotNull();
            // Parse, don't string-match: Postgres jsonb normalises the payload (key order, spacing).
            assertThat(new ObjectMapper().readTree(found.value()).get("bookingId").asText()).isEqualTo(bookingId);
            assertThat(new String(found.headers().lastHeader("messageId").value(), StandardCharsets.UTF_8)).isNotBlank();
        }

        // The relay marks the row AFTER Kafka acknowledged the send, so it can trail the consumer slightly.
        String publishedAt = null;
        for (int i = 0; i < 50 && publishedAt == null; i++) {
            publishedAt = jdbc.queryForObject(
                    "SELECT published_at::text FROM outbox_events WHERE aggregate_id = ?", String.class, bookingId);
            if (publishedAt == null) {
                sleep(100);
            }
        }
        assertThat(publishedAt).as("outbox row marked published").isNotNull();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
