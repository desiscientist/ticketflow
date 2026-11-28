package com.ticketflow.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurationPackage;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.data.jpa.JpaRepositoriesAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;

/**
 * Adding the outbox jar to a service is enough: this registers the entity and repository
 * (via @AutoConfigurationPackage), the writer, and the relay. The service only has to
 * create the outbox_events table in its Flyway migrations.
 */
@AutoConfiguration(before = {HibernateJpaAutoConfiguration.class, JpaRepositoriesAutoConfiguration.class})
@AutoConfigurationPackage(basePackageClasses = OutboxEvent.class)
@EnableScheduling
public class OutboxAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    public OutboxWriter outboxWriter(OutboxRepository repository, ObjectMapper objectMapper, Clock clock) {
        return new OutboxWriter(repository, objectMapper, clock);
    }

    /** ticketflow.outbox.relay-enabled=false turns the relay off (e.g. in tests that assert on the table). */
    @Bean
    @ConditionalOnProperty(name = "ticketflow.outbox.relay-enabled", havingValue = "true", matchIfMissing = true)
    public OutboxRelay outboxRelay(OutboxRepository repository,
                                   KafkaTemplate<String, String> kafkaTemplate,
                                   PlatformTransactionManager transactionManager,
                                   Clock clock,
                                   MeterRegistry meterRegistry,
                                   @Value("${ticketflow.outbox.batch-size:200}") int batchSize,
                                   @Value("${ticketflow.outbox.send-timeout-ms:5000}") long sendTimeoutMs,
                                   @Value("${ticketflow.outbox.retention-hours:24}") long retentionHours) {
        return new OutboxRelay(repository, kafkaTemplate, new TransactionTemplate(transactionManager), clock,
                meterRegistry, batchSize, Duration.ofMillis(sendTimeoutMs), Duration.ofHours(retentionHours));
    }
}
