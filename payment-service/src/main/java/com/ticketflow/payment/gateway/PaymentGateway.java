package com.ticketflow.payment.gateway;

/**
 * An external payment provider (Stripe, Razorpay, ...). Every call carries an idempotency
 * key: calling charge() twice with the same key returns the FIRST result and never bills
 * twice. That contract is what makes retrying after a timeout safe.
 */
public interface PaymentGateway {

    /**
     * @throws PaymentTimeoutException if the provider did not answer in time. The outcome is
     *         UNKNOWN (the charge may have gone through), so the caller must retry with the
     *         same key, never assume failure.
     */
    ChargeResult charge(String idempotencyKey, long amountCents);

    /** Refund a successful charge, or void one that is still in flight. Idempotent. */
    void refund(String idempotencyKey);

    record ChargeResult(boolean success, String failureReason) {

        public static ChargeResult ok() {
            return new ChargeResult(true, null);
        }

        public static ChargeResult declined(String reason) {
            return new ChargeResult(false, reason);
        }
    }
}
