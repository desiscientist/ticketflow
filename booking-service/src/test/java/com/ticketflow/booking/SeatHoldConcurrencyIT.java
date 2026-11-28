package com.ticketflow.booking;

import com.ticketflow.booking.dto.HoldSeatsRequest;
import com.ticketflow.booking.lock.SeatLockService;
import com.ticketflow.booking.repository.BookingRepository;
import com.ticketflow.booking.service.BookingLifecycleService;
import com.ticketflow.booking.service.BookingMetrics;
import com.ticketflow.booking.service.BookingService;
import com.ticketflow.booking.service.SeatUnavailableException;
import com.ticketflow.booking.support.BookingIntegrationTestBase;
import com.ticketflow.outbox.OutboxWriter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * THE core guarantee: no seat is ever sold twice, even when 1,000 threads race for it.
 *
 * <p>All threads wait on a start gate (CountDownLatch) and are released at the same instant,
 * which maximises contention. We then check the outcome three ways: the return values,
 * the database rows, and the outbox (exactly one booking.created event).
 */
class SeatHoldConcurrencyIT extends BookingIntegrationTestBase {

    private static final int THREADS = 1000;

    @Autowired BookingService bookingService;
    @Autowired BookingRepository bookingRepository;
    @Autowired OutboxWriter outboxWriter;
    @Autowired BookingLifecycleService lifecycle;
    @Autowired PlatformTransactionManager transactionManager;

    @Test
    void exactlyOneOfAThousandConcurrentRequestsGetsTheSeat() throws Exception {
        RaceResult result = race(bookingService, THREADS, i -> List.of(7L));

        assertThat(result.unexpected).as("unexpected errors").isEmpty();
        assertThat(result.succeeded.get()).as("successful holds").isEqualTo(1);
        assertThat(result.rejected.get()).as("SEAT_UNAVAILABLE rejections").isEqualTo(THREADS - 1);
        assertThat(activeBookingsForSeat(7)).as("active rows for seat 7 in Postgres").isEqualTo(1);
        assertThat(outboxRows("booking.created")).as("booking.created events").isEqualTo(1);
    }

    /**
     * Same race with Redis DOWN. SeatLockService fails open, so every thread reaches Postgres,
     * and the partial unique index alone must still let exactly one through.
     */
    @Test
    void exactlyOneWinsEvenWhenRedisIsDown() throws Exception {
        BookingService withDeadRedis = new BookingService(bookingRepository,
                new SeatLockService(unreachableRedis(), new SimpleMeterRegistry(), true),
                catalogClient, outboxWriter, lifecycle, transactionManager,
                new BookingMetrics(new SimpleMeterRegistry()), clock, Duration.ofMinutes(5), Duration.ofSeconds(60));

        RaceResult result = race(withDeadRedis, THREADS, i -> List.of(8L));

        assertThat(result.unexpected).as("unexpected errors").isEmpty();
        assertThat(result.succeeded.get()).isEqualTo(1);
        assertThat(result.rejected.get()).isEqualTo(THREADS - 1);
        assertThat(activeBookingsForSeat(8)).isEqualTo(1);
    }

    /**
     * Overlapping multi-seat requests: 500 threads each grab 1-3 random seats out of 10.
     * Whatever the interleaving, no seat may end up in two active bookings.
     */
    @Test
    void overlappingMultiSeatRequestsNeverDoubleBook() throws Exception {
        RaceResult result = race(bookingService, 500, i -> {
            ThreadLocalRandom r = ThreadLocalRandom.current();
            int count = r.nextInt(1, 4);
            List<Long> seats = new ArrayList<>();
            while (seats.size() < count) {
                long seat = r.nextLong(11, 21); // seats 11..20
                if (!seats.contains(seat)) {
                    seats.add(seat);
                }
            }
            return seats;
        });

        assertThat(result.unexpected).isEmpty();
        assertThat(result.succeeded.get()).isBetween(1, 10);
        for (long seat = 11; seat <= 20; seat++) {
            assertThat(activeBookingsForSeat(seat)).as("seat %d", seat).isLessThanOrEqualTo(1);
        }
        // Every seat held in Postgres is also locked in Redis by the same booking.
        Long heldSeats = jdbc.queryForObject("SELECT count(*) FROM booking_seats WHERE status = 'PENDING'", Long.class);
        Integer lockedSeats = redis.keys("seat-lock:{" + EVENT_ID + "}:*").size();
        assertThat(lockedSeats.longValue()).isEqualTo(heldSeats);
    }

    private RaceResult race(BookingService service, int threads, SeatPicker picker) throws InterruptedException {
        RaceResult result = new RaceResult();
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        for (int i = 0; i < threads; i++) {
            int user = i;
            pool.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    service.hold("user-" + user, new HoldSeatsRequest(EVENT_ID, picker.pick(user)));
                    result.succeeded.incrementAndGet();
                } catch (SeatUnavailableException e) {
                    result.rejected.incrementAndGet();
                } catch (Throwable t) {
                    result.unexpected.add(t);
                }
            });
        }
        ready.await();
        start.countDown(); // release all threads at once
        pool.shutdown();
        assertThat(pool.awaitTermination(2, TimeUnit.MINUTES)).as("all threads finished").isTrue();
        return result;
    }

    private static StringRedisTemplate unreachableRedis() {
        LettuceClientConfiguration client = LettuceClientConfiguration.builder()
                .commandTimeout(Duration.ofMillis(200))
                .build();
        LettuceConnectionFactory factory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration("localhost", 1), client); // nothing listens on port 1
        factory.afterPropertiesSet();
        factory.start();
        return new StringRedisTemplate(factory);
    }

    @FunctionalInterface
    interface SeatPicker {
        List<Long> pick(int user);
    }

    static class RaceResult {
        final AtomicInteger succeeded = new AtomicInteger();
        final AtomicInteger rejected = new AtomicInteger();
        final List<Throwable> unexpected = Collections.synchronizedList(new ArrayList<>());
    }
}
