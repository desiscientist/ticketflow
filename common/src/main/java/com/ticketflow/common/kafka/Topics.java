package com.ticketflow.common.kafka;

import java.util.List;

/**
 * Every Kafka topic in the system, in one place. A typo in a topic name is a silent
 * bug (the producer writes somewhere nobody reads), so nobody hard-codes these strings.
 * Broker auto-creation is off; TicketflowKafkaAutoConfiguration declares the topics.
 */
public final class Topics {

    public static final String BOOKING_CREATED = "booking.created";
    public static final String BOOKING_CONFIRMED = "booking.confirmed";
    public static final String BOOKING_CANCELLED = "booking.cancelled";
    public static final String PAYMENT_SUCCEEDED = "payment.succeeded";
    public static final String PAYMENT_FAILED = "payment.failed";

    /** Dead-letter topic suffix. Set explicitly on the recoverer (the library default differs between versions). */
    public static final String DLT_SUFFIX = ".DLT";

    public static final List<String> ALL = List.of(
            BOOKING_CREATED, BOOKING_CONFIRMED, BOOKING_CANCELLED, PAYMENT_SUCCEEDED, PAYMENT_FAILED);

    private Topics() {
    }
}
