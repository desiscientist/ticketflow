package com.ticketflow.payment;

import com.ticketflow.common.events.BookingCancelledEvent;
import com.ticketflow.common.events.BookingCreatedEvent;
import com.ticketflow.payment.domain.PaymentStatus;
import com.ticketflow.payment.gateway.PaymentGateway;
import com.ticketflow.payment.gateway.PaymentTimeoutException;
import com.ticketflow.payment.repository.PaymentRepository;
import com.ticketflow.payment.service.PaymentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * "Duplicate messages never charge twice", proven against a real Postgres.
 * The gateway is a controllable fake that counts REAL charges (distinct idempotency keys).
 */
@SpringBootTest
@Import(PaymentIdempotencyIT.FakeGatewayConfig.class)
class PaymentIdempotencyIT {

    private static final boolean LOCAL = Boolean.getBoolean("it.local");
    static final PostgreSQLContainer<?> POSTGRES;

    static {
        POSTGRES = LOCAL ? null : new PostgreSQLContainer<>(DockerImageName.parse("postgres:17-alpine"));
        if (POSTGRES != null) {
            POSTGRES.start();
        }
    }

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        if (LOCAL) {
            registry.add("spring.datasource.url", () -> "jdbc:postgresql://localhost:5433/payment_it");
        } else {
            registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
            registry.add("spring.datasource.username", POSTGRES::getUsername);
            registry.add("spring.datasource.password", POSTGRES::getPassword);
        }
        registry.add("spring.kafka.listener.auto-startup", () -> false);
        registry.add("spring.kafka.admin.auto-create", () -> false);
        registry.add("ticketflow.outbox.relay-enabled", () -> false);
    }

    @Autowired PaymentService paymentService;
    @Autowired PaymentRepository paymentRepository;
    @Autowired FakeGateway gateway;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void reset() {
        jdbc.execute("TRUNCATE payments, outbox_events");
        gateway.reset();
    }

    private static BookingCreatedEvent created(UUID bookingId) {
        return new BookingCreatedEvent(UUID.randomUUID(), Instant.now(), bookingId, "alice", 1L, List.of(1L), 2500L,
                Instant.now().plusSeconds(300));
    }

    private static BookingCancelledEvent cancelled(UUID bookingId, String reason) {
        return new BookingCancelledEvent(UUID.randomUUID(), Instant.now(), bookingId, "alice", 1L, List.of(1L), reason);
    }

    private PaymentStatus statusOf(UUID bookingId) {
        return paymentRepository.findByBookingId(bookingId).orElseThrow().getStatus();
    }

    private long outbox(String topic) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE topic = ?", Long.class, topic);
        return n == null ? 0 : n;
    }

    @Test
    void redeliveredMessageIsNotChargedAgain() {
        UUID booking = UUID.randomUUID();
        BookingCreatedEvent event = created(booking);

        paymentService.processBookingCreated(event);
        paymentService.processBookingCreated(event);
        paymentService.processBookingCreated(created(booking)); // same booking, new message id

        assertThat(gateway.realCharges.get()).isEqualTo(1);
        assertThat(paymentRepository.count()).isEqualTo(1);
        assertThat(statusOf(booking)).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(outbox("payment.succeeded")).isEqualTo(1);
    }

    @Test
    void concurrentDuplicatesChargeOnceAndNeverRefundTheRealPayment() throws Exception {
        UUID booking = UUID.randomUUID();
        BookingCreatedEvent event = created(booking);
        int threads = 20;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                start.await();
                try {
                    paymentService.processBookingCreated(event);
                } catch (RuntimeException expected) {
                    // concurrent insert hit the unique key: in production Kafka would retry
                }
                return null;
            });
        }
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();

        assertThat(gateway.realCharges.get()).isEqualTo(1);
        assertThat(gateway.refunds).isEmpty();
        assertThat(statusOf(booking)).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(outbox("payment.succeeded")).isEqualTo(1);
    }

    @Test
    void timeoutIsRetriedWithTheSameKeyAndChargedOnce() {
        UUID booking = UUID.randomUUID();
        gateway.timeoutsToThrow.set(1); // the charge happens, but our call times out

        assertThatThrownBy(() -> paymentService.processBookingCreated(created(booking)))
                .isInstanceOf(PaymentTimeoutException.class);
        assertThat(statusOf(booking)).isEqualTo(PaymentStatus.PROCESSING);

        paymentService.processBookingCreated(created(booking)); // Kafka retry

        assertThat(statusOf(booking)).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(paymentRepository.findByBookingId(booking).orElseThrow().getAttempts()).isEqualTo(2);
        assertThat(gateway.realCharges.get()).isEqualTo(1);
    }

    @Test
    void declinedPaymentPublishesPaymentFailed() {
        UUID booking = UUID.randomUUID();
        gateway.succeed = false;

        paymentService.processBookingCreated(created(booking));

        assertThat(statusOf(booking)).isEqualTo(PaymentStatus.FAILED);
        assertThat(outbox("payment.failed")).isEqualTo(1);
        assertThat(outbox("payment.succeeded")).isZero();
    }

    @Test
    void cancellationBeforeChargeMeansNoChargeEver() {
        UUID booking = UUID.randomUUID();

        paymentService.processBookingCancelled(cancelled(booking, "USER_CANCELLED"));
        paymentService.processBookingCreated(created(booking)); // arrives late

        assertThat(gateway.realCharges.get()).isZero();
        assertThat(statusOf(booking)).isEqualTo(PaymentStatus.CANCELLED);
        assertThat(outbox("payment.succeeded")).isZero();
    }

    @Test
    void latePaymentIsRefundedWhenTheBookingWasCancelled() {
        UUID booking = UUID.randomUUID();
        paymentService.processBookingCreated(created(booking));

        paymentService.processBookingCancelled(cancelled(booking, "HOLD_EXPIRED"));
        paymentService.processBookingCancelled(cancelled(booking, "HOLD_EXPIRED")); // duplicate

        assertThat(statusOf(booking)).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(gateway.refunds).containsExactly("pay-" + booking);
    }

    @Test
    void cancellationDuringAnInFlightChargeVoidsIt() {
        UUID booking = UUID.randomUUID();
        gateway.timeoutsToThrow.set(1);
        assertThatThrownBy(() -> paymentService.processBookingCreated(created(booking)))
                .isInstanceOf(PaymentTimeoutException.class);

        paymentService.processBookingCancelled(cancelled(booking, "HOLD_EXPIRED"));
        paymentService.processBookingCreated(created(booking)); // the Kafka retry arrives afterwards

        assertThat(statusOf(booking)).isEqualTo(PaymentStatus.CANCELLED);
        assertThat(gateway.refunds).containsExactly("pay-" + booking);
        assertThat(outbox("payment.succeeded")).isZero();
    }

    /** Provider-side idempotency, like a real gateway: one stored result per key. */
    static class FakeGateway implements PaymentGateway {
        final Map<String, ChargeResult> results = new ConcurrentHashMap<>();
        final Set<String> refunds = ConcurrentHashMap.newKeySet();
        final AtomicInteger realCharges = new AtomicInteger();
        final AtomicInteger timeoutsToThrow = new AtomicInteger();
        volatile boolean succeed = true;

        void reset() {
            results.clear();
            refunds.clear();
            realCharges.set(0);
            timeoutsToThrow.set(0);
            succeed = true;
        }

        @Override
        public ChargeResult charge(String key, long amountCents) {
            ChargeResult result = results.computeIfAbsent(key, k -> {
                realCharges.incrementAndGet();
                return succeed ? ChargeResult.ok() : ChargeResult.declined("Card declined");
            });
            if (timeoutsToThrow.getAndDecrement() > 0) {
                throw new PaymentTimeoutException(key, 0); // charged, but the answer got lost
            }
            return result;
        }

        @Override
        public void refund(String key) {
            refunds.add(key);
        }
    }

    @TestConfiguration
    static class FakeGatewayConfig {
        @Bean
        @Primary
        FakeGateway fakeGateway() {
            return new FakeGateway();
        }
    }
}
