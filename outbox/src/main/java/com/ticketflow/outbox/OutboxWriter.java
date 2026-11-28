package com.ticketflow.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

/**
 * The only way services publish events. Instead of calling Kafka directly (a "dual write"
 * that can leave the DB committed and the message lost, or the reverse), we insert a row
 * into outbox_events inside the caller's transaction. OutboxRelay ships it to Kafka later.
 */
public class OutboxWriter {

    private final OutboxRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public OutboxWriter(OutboxRepository repository, ObjectMapper objectMapper, Clock clock) {
        this.repository = repository;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    /**
     * MANDATORY: fail fast if there is no surrounding transaction. Without one, the outbox row
     * would commit on its own and lose the all-or-nothing guarantee that is the whole point.
     *
     * @param messageId    unique id of the message (consumers de-duplicate on it)
     * @param aggregateId  the entity this event is about (e.g. the booking id)
     * @param key          Kafka key: messages with the same key go to the same partition, in order
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void write(String topic, String key, UUID messageId, String aggregateId, Object event) {
        String payload;
        try {
            payload = objectMapper.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize " + event.getClass().getSimpleName(), e);
        }
        repository.save(new OutboxEvent(messageId.toString(), aggregateId, event.getClass().getSimpleName(),
                topic, key, payload, Instant.now(clock)));
    }
}
