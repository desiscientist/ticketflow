package com.ticketflow.notification.service;

import com.ticketflow.common.events.BookingCancelledEvent;
import com.ticketflow.common.events.BookingConfirmedEvent;
import com.ticketflow.notification.sender.EmailSender;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class NotificationServiceTest {

    @Mock EmailSender emailSender;
    @Mock StringRedisTemplate redis;
    @Mock ValueOperations<String, String> values;

    private NotificationService service;

    @BeforeEach
    void setUp() {
        when(redis.opsForValue()).thenReturn(values);
        service = new NotificationService(emailSender, redis, new SimpleMeterRegistry());
    }

    private static BookingConfirmedEvent confirmed(UUID messageId) {
        return new BookingConfirmedEvent(messageId, Instant.now(), UUID.randomUUID(), "alice", 1L, List.of(1L, 2L), 25000L);
    }

    @Test
    void sendsConfirmationOnFirstDelivery() {
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);

        service.bookingConfirmed(confirmed(UUID.randomUUID()));

        verify(emailSender).send(eq("alice@example.com"), contains("confirmed"), contains("250.00"));
    }

    @Test
    void duplicateDeliveryDoesNotSendASecondEmail() {
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(false);

        service.bookingConfirmed(confirmed(UUID.randomUUID()));

        verify(emailSender, never()).send(any(), any(), any());
    }

    @Test
    void redisOutageStillSendsTheEmail() {
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenThrow(new RedisConnectionFailureException("down"));

        service.bookingCancelled(new BookingCancelledEvent(UUID.randomUUID(), Instant.now(), UUID.randomUUID(),
                "bob", 1L, List.of(3L), "HOLD_EXPIRED"));

        verify(emailSender).send(eq("bob@example.com"), contains("cancelled"), contains("hold expired"));
    }
}
