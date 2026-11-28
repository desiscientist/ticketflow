package com.ticketflow.payment.gateway;

/** Retryable: the payment's outcome is unknown, so the message is retried with the same idempotency key. */
public class PaymentTimeoutException extends RuntimeException {

    public PaymentTimeoutException(String idempotencyKey, long timeoutMs) {
        super("Payment gateway did not answer within " + timeoutMs + " ms for key " + idempotencyKey);
    }
}
