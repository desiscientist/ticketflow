package com.ticketflow.outbox;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Polls outbox_events and publishes unpublished rows to Kafka.
 *
 * <p>Delivery is <b>at-least-once</b>: if we crash after Kafka acked a message but before
 * the "published" mark commits, the row is sent again on the next poll. That is why every
 * consumer is idempotent. Exactly-once across a DB and Kafka is not achievable cheaply;
 * at-least-once plus idempotent consumers is the standard answer.
 *
 * <p>If Kafka is down, rows simply pile up in the table (the business transaction already
 * committed) and drain when Kafka returns. Nothing is lost.
 */
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final OutboxRepository repository;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final int batchSize;
    private final Duration sendTimeout;
    private final Duration retention;
    private final Counter published;
    private final Counter failed;

    public OutboxRelay(OutboxRepository repository, KafkaTemplate<String, String> kafkaTemplate,
                       TransactionTemplate transactionTemplate, Clock clock, MeterRegistry meterRegistry,
                       int batchSize, Duration sendTimeout, Duration retention) {
        this.repository = repository;
        this.kafkaTemplate = kafkaTemplate;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock;
        this.batchSize = batchSize;
        this.sendTimeout = sendTimeout;
        this.retention = retention;
        this.published = Counter.builder("ticketflow.outbox.published").register(meterRegistry);
        this.failed = Counter.builder("ticketflow.outbox.failed").register(meterRegistry);
        Gauge.builder("ticketflow.outbox.pending", repository, OutboxRepository::countPending)
                .description("Outbox rows not yet published to Kafka")
                .register(meterRegistry);
    }

    @Scheduled(fixedDelayString = "${ticketflow.outbox.poll-interval-ms:100}")
    public void publishPending() {
        try {
            // Under load, keep draining full batches instead of waiting for the next tick.
            Integer sent;
            do {
                sent = transactionTemplate.execute(status -> publishBatch());
            } while (sent != null && sent == batchSize);
        } catch (RuntimeException e) {
            log.warn("Outbox relay run failed, will retry on the next tick: {}", e.toString());
        }
    }

    /** @return how many rows were published (stops at the first failure to keep ordering). */
    int publishBatch() {
        List<OutboxEvent> batch = repository.lockNextBatch(batchSize);
        if (batch.isEmpty()) {
            return 0;
        }

        // Send the whole batch asynchronously, then wait: one network round trip per batch, not per row.
        List<CompletableFuture<SendResult<String, String>>> futures = new ArrayList<>(batch.size());
        for (OutboxEvent event : batch) {
            ProducerRecord<String, String> record =
                    new ProducerRecord<>(event.getTopic(), event.getMessageKey(), event.getPayload());
            record.headers().add("messageId", event.getMessageId().getBytes(StandardCharsets.UTF_8));
            record.headers().add("eventType", event.getEventType().getBytes(StandardCharsets.UTF_8));
            futures.add(kafkaTemplate.send(record));
        }

        int sent = 0;
        Instant now = Instant.now(clock);
        for (int i = 0; i < batch.size(); i++) {
            OutboxEvent event = batch.get(i);
            try {
                futures.get(i).get(sendTimeout.toMillis(), TimeUnit.MILLISECONDS);
                event.markPublished(now);
                published.increment();
                sent++;
            } catch (ExecutionException | TimeoutException e) {
                event.markFailed(e.toString());
                failed.increment();
                log.warn("Outbox publish failed for id={} topic={} attempts={}: {}",
                        event.getId(), event.getTopic(), event.getAttempts(), e.toString());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return sent;
    }

    /** Published rows are only useful for debugging; keep a day of them, then delete. */
    @Scheduled(fixedDelayString = "${ticketflow.outbox.cleanup-interval-ms:3600000}", initialDelay = 60_000)
    public void deleteOldPublished() {
        Integer deleted = transactionTemplate.execute(status ->
                repository.deletePublishedBefore(Instant.now(clock).minus(retention)));
        if (deleted != null && deleted > 0) {
            log.info("Deleted {} published outbox rows older than {}", deleted, retention);
        }
    }
}
