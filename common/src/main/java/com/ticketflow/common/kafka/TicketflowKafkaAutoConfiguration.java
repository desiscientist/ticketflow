package com.ticketflow.common.kafka;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.converter.RecordMessageConverter;
import org.springframework.kafka.support.converter.StringJsonMessageConverter;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;

import java.util.ArrayList;
import java.util.List;

/**
 * Kafka conventions shared by every service:
 * <ul>
 *   <li>Messages are JSON strings; listener parameters are converted to the event records.</li>
 *   <li>A failing record is retried with exponential backoff (transient faults such as a DB blip
 *       or a payment timeout), then published to {@code <topic>.DLT}, so one poison message
 *       never blocks its partition forever.</li>
 *   <li>All topics and their DLTs are declared up front (broker auto-create is off).</li>
 * </ul>
 * Spring Boot wires the CommonErrorHandler and RecordMessageConverter beans into the
 * default listener container factory automatically.
 */
@AutoConfiguration
@ConditionalOnClass(KafkaOperations.class)
public class TicketflowKafkaAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(TicketflowKafkaAutoConfiguration.class);

    @Bean
    @ConditionalOnMissingBean(RecordMessageConverter.class)
    public RecordMessageConverter ticketflowJsonMessageConverter(ObjectMapper objectMapper) {
        return new StringJsonMessageConverter(objectMapper);
    }

    @Bean
    @ConditionalOnMissingBean(CommonErrorHandler.class)
    public CommonErrorHandler ticketflowKafkaErrorHandler(
            KafkaOperations<?, ?> kafkaOperations,
            ObjectProvider<MeterRegistry> meterRegistry,
            @Value("${ticketflow.kafka.retry.initial-interval-ms:500}") long initialIntervalMs,
            @Value("${ticketflow.kafka.retry.max-retries:4}") int maxRetries) {

        // Name the DLT explicitly instead of relying on the library default (which is "-dlt" in
        // Spring Kafka 3.x, not ".DLT"). If the DLT does not exist, publishing fails, the record
        // is redelivered forever, and that one poison message blocks its whole partition.
        DeadLetterPublishingRecoverer dlt = new DeadLetterPublishingRecoverer(kafkaOperations,
                (record, exception) -> new TopicPartition(record.topic() + Topics.DLT_SUFFIX, record.partition())) {
            @Override
            public void accept(ConsumerRecord<?, ?> record, Consumer<?, ?> consumer, Exception exception) {
                log.error("Retries exhausted, sending to DLT: topic={} partition={} offset={} key={} cause={}",
                        record.topic(), record.partition(), record.offset(), record.key(),
                        rootCauseMessage(exception));
                super.accept(record, consumer, exception); // throws if the DLT publish fails
                meterRegistry.ifAvailable(registry -> Counter.builder("ticketflow.kafka.dead.letters")
                        .description("Records sent to a dead-letter topic")
                        .tag("topic", record.topic())
                        .register(registry)
                        .increment());
            }
        };

        // 500ms, 1s, 2s, 4s: rides out a short outage without hammering a struggling dependency.
        ExponentialBackOffWithMaxRetries backOff = new ExponentialBackOffWithMaxRetries(maxRetries);
        backOff.setInitialInterval(initialIntervalMs);
        backOff.setMultiplier(2.0);
        backOff.setMaxInterval(10_000);

        DefaultErrorHandler handler = new DefaultErrorHandler(dlt, backOff);
        // Retrying bad data only delays the inevitable: send it to the DLT immediately.
        handler.addNotRetryableExceptions(NonRetryableException.class, IllegalArgumentException.class);
        return handler;
    }

    @Bean
    public KafkaAdmin.NewTopics ticketflowTopics(
            @Value("${ticketflow.kafka.partitions:6}") int partitions,
            @Value("${ticketflow.kafka.replicas:1}") int replicas) {
        List<NewTopic> topics = new ArrayList<>();
        for (String name : Topics.ALL) {
            topics.add(TopicBuilder.name(name).partitions(partitions).replicas(replicas).build());
            // Same partition count: by default the recoverer writes to the same partition number.
            topics.add(TopicBuilder.name(name + Topics.DLT_SUFFIX).partitions(partitions).replicas(replicas).build());
        }
        return new KafkaAdmin.NewTopics(topics.toArray(NewTopic[]::new));
    }

    private static String rootCauseMessage(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getClass().getSimpleName() + ": " + root.getMessage();
    }
}
