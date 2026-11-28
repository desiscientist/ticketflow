package com.ticketflow.payment.gateway;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * A fake provider that behaves like a real one:
 * <ul>
 *   <li>random latency, and a configurable share of declines,</li>
 *   <li>occasionally a very slow call that exceeds our client timeout. The provider still
 *       finishes it and stores the result, just like a real charge that went through while
 *       our HTTP call timed out,</li>
 *   <li>results are stored per idempotency key: a repeated charge returns the stored result,
 *       and {@code ticketflow_payment_gateway_charges_total} counts only REAL charges, which
 *       is how the tests prove "duplicate messages never charge twice".</li>
 * </ul>
 */
@Component
public class SimulatedPaymentGateway implements PaymentGateway {

    private static final Logger log = LoggerFactory.getLogger(SimulatedPaymentGateway.class);

    private final Map<String, CompletableFuture<ChargeResult>> charges = new ConcurrentHashMap<>();
    private final Map<String, Boolean> refunded = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    private final double successRate;
    private final long minDelayMs;
    private final long maxDelayMs;
    private final double slowCallRate;
    private final long slowCallDelayMs;
    private final long clientTimeoutMs;

    private final Counter realCharges;
    private final Counter refunds;
    private final Timer latency;

    public SimulatedPaymentGateway(MeterRegistry registry,
                                   @Value("${ticketflow.payment.gateway.success-rate:0.8}") double successRate,
                                   @Value("${ticketflow.payment.gateway.min-delay-ms:50}") long minDelayMs,
                                   @Value("${ticketflow.payment.gateway.max-delay-ms:300}") long maxDelayMs,
                                   @Value("${ticketflow.payment.gateway.slow-call-rate:0.02}") double slowCallRate,
                                   @Value("${ticketflow.payment.gateway.slow-call-delay-ms:3000}") long slowCallDelayMs,
                                   @Value("${ticketflow.payment.gateway.client-timeout-ms:2000}") long clientTimeoutMs) {
        this.successRate = successRate;
        this.minDelayMs = minDelayMs;
        this.maxDelayMs = maxDelayMs;
        this.slowCallRate = slowCallRate;
        this.slowCallDelayMs = slowCallDelayMs;
        this.clientTimeoutMs = clientTimeoutMs;
        this.realCharges = Counter.builder("ticketflow.payment.gateway.charges")
                .description("Charges actually executed by the provider (retries with a known key excluded)")
                .register(registry);
        this.refunds = Counter.builder("ticketflow.payment.gateway.refunds").register(registry);
        this.latency = Timer.builder("ticketflow.payment.gateway.latency").publishPercentileHistogram().register(registry);
    }

    @Override
    public ChargeResult charge(String idempotencyKey, long amountCents) {
        // computeIfAbsent: the first call starts the charge; every later call with the same key
        // gets the same future, which is the provider-side idempotency.
        CompletableFuture<ChargeResult> future = charges.computeIfAbsent(idempotencyKey,
                key -> CompletableFuture.supplyAsync(() -> execute(key, amountCents), executor));
        long start = System.nanoTime();
        try {
            return future.get(clientTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new PaymentTimeoutException(idempotencyKey, clientTimeoutMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PaymentTimeoutException(idempotencyKey, clientTimeoutMs);
        } catch (ExecutionException e) {
            throw new IllegalStateException("Gateway error", e.getCause());
        } finally {
            latency.record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
        }
    }

    private ChargeResult execute(String key, long amountCents) {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        long delay = random.nextDouble() < slowCallRate
                ? slowCallDelayMs
                : random.nextLong(minDelayMs, Math.max(minDelayMs + 1, maxDelayMs));
        sleep(delay);
        if (refunded.containsKey(key)) {
            return ChargeResult.declined("Voided before completion");
        }
        realCharges.increment();
        if (random.nextDouble() < successRate) {
            log.debug("Charged {} cents for {} in {} ms", amountCents, key, delay);
            return ChargeResult.ok();
        }
        return ChargeResult.declined(random.nextBoolean() ? "Card declined" : "Insufficient funds");
    }

    @Override
    public void refund(String idempotencyKey) {
        if (refunded.putIfAbsent(idempotencyKey, Boolean.TRUE) == null) {
            refunds.increment();
            log.info("Refunded/voided payment {}", idempotencyKey);
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
