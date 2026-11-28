package com.ticketflow.common.kafka;

/**
 * Throw from a Kafka listener when retrying cannot help (bad data, broken invariant).
 * The error handler skips the retries and sends the record straight to the dead-letter topic.
 */
public class NonRetryableException extends RuntimeException {

    public NonRetryableException(String message) {
        super(message);
    }

    public NonRetryableException(String message, Throwable cause) {
        super(message, cause);
    }
}
