package com.ticketflow.payment.gateway;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SimulatedPaymentGatewayTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private SimulatedPaymentGateway gateway(double successRate, double slowRate, long slowDelayMs, long timeoutMs) {
        return new SimulatedPaymentGateway(registry, successRate, 1, 5, slowRate, slowDelayMs, timeoutMs);
    }

    private double realCharges() {
        return registry.get("ticketflow.payment.gateway.charges").counter().count();
    }

    @Test
    void sameIdempotencyKeyIsChargedOnceAndReturnsTheSameResult() {
        SimulatedPaymentGateway gateway = gateway(0.5, 0, 0, 1000);

        PaymentGateway.ChargeResult first = gateway.charge("pay-1", 1000);
        for (int i = 0; i < 10; i++) {
            assertThat(gateway.charge("pay-1", 1000)).isEqualTo(first);
        }

        assertThat(realCharges()).isEqualTo(1.0);
    }

    @Test
    void timeoutLeavesTheChargeRunningAndARetryGetsItsResult() throws InterruptedException {
        SimulatedPaymentGateway gateway = gateway(1.0, 1.0, 300, 100); // every call takes 300 ms, client waits 100 ms

        assertThatThrownBy(() -> gateway.charge("pay-2", 1000)).isInstanceOf(PaymentTimeoutException.class);
        Thread.sleep(400); // the provider finishes the charge in the background

        assertThat(gateway.charge("pay-2", 1000).success()).isTrue();
        assertThat(realCharges()).as("retry after timeout did not charge again").isEqualTo(1.0);
    }

    @Test
    void refundBeforeCompletionVoidsTheCharge() throws InterruptedException {
        SimulatedPaymentGateway gateway = gateway(1.0, 1.0, 200, 50);

        assertThatThrownBy(() -> gateway.charge("pay-3", 1000)).isInstanceOf(PaymentTimeoutException.class);
        gateway.refund("pay-3");
        Thread.sleep(300);

        assertThat(gateway.charge("pay-3", 1000).success()).isFalse();
        assertThat(realCharges()).isZero();
    }
}
