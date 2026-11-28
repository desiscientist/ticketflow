package com.ticketflow.notification.service;

import com.ticketflow.common.events.BookingCancelledEvent;
import com.ticketflow.common.events.BookingConfirmedEvent;
import com.ticketflow.notification.sender.EmailSender;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.UUID;

/**
 * Sends one email per booking outcome.
 *
 * <p>De-duplication: Kafka may redeliver a message, and nobody wants two "you're booked"
 * emails. Before sending we SET NX {@code notification:sent:<messageId>} with a 7-day TTL;
 * only the first delivery wins. This service has no database, so Redis holds the
 * "already processed" set.
 *
 * <p>If Redis is down we send anyway: a rare duplicate email is better than a missing
 * confirmation. That is a conscious trade-off (at-least-once over at-most-once).
 */
@Service
public class NotificationService {

    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);
    private static final Duration DEDUP_TTL = Duration.ofDays(7);

    private final EmailSender emailSender;
    private final StringRedisTemplate redis;
    private final MeterRegistry registry;

    public NotificationService(EmailSender emailSender, StringRedisTemplate redis, MeterRegistry registry) {
        this.emailSender = emailSender;
        this.redis = redis;
        this.registry = registry;
    }

    public void bookingConfirmed(BookingConfirmedEvent event) {
        if (!firstDelivery(event.messageId())) {
            return;
        }
        emailSender.send(emailOf(event.userId()),
                "Your tickets are confirmed",
                "Booking %s for event %d is CONFIRMED. Seats %s. Total %s."
                        .formatted(event.bookingId(), event.eventId(), event.seatIds(), money(event.amountCents())));
        count("confirmed");
    }

    public void bookingCancelled(BookingCancelledEvent event) {
        if (!firstDelivery(event.messageId())) {
            return;
        }
        String why = switch (event.reason()) {
            case "HOLD_EXPIRED" -> "your hold expired before payment completed";
            case "PAYMENT_FAILED" -> "the payment did not go through";
            case "USER_CANCELLED" -> "you released the seats";
            default -> event.reason();
        };
        emailSender.send(emailOf(event.userId()),
                "Your booking was cancelled",
                "Booking %s for event %d was cancelled because %s. Any charge will be refunded."
                        .formatted(event.bookingId(), event.eventId(), why));
        count("cancelled");
    }

    private boolean firstDelivery(UUID messageId) {
        try {
            Boolean first = redis.opsForValue().setIfAbsent("notification:sent:" + messageId, "1", DEDUP_TTL);
            if (Boolean.FALSE.equals(first)) {
                log.info("Duplicate message {} ignored", messageId);
                count("duplicate");
                return false;
            }
            return true;
        } catch (DataAccessException e) {
            log.warn("Redis unavailable for de-duplication, sending anyway: {}", e.toString());
            return true;
        }
    }

    /** Demo only: the user id is the username, so we derive an address. A real system calls a user service. */
    private static String emailOf(String userId) {
        return userId + "@example.com";
    }

    private static String money(long cents) {
        return "%d.%02d".formatted(cents / 100, cents % 100);
    }

    private void count(String outcome) {
        Counter.builder("ticketflow.notifications").tag("outcome", outcome).register(registry).increment();
    }
}
