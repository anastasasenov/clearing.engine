package com.clearing.shell.adapter.out.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Outgoing PostgreSQL persistence adapter implementing the <b>Transactional Outbox</b> pattern
 * over the {@code outbox_events} table.
 *
 * <p>Architectural guarantees:
 * <ul>
 *   <li><b>Atomic Commit:</b> Enqueues outbound {@code pacs.002.001.10} XML status reports inside
 *       the exact same ACID database transaction that updates {@code payment_instructions} and
 *       {@code ledger_entries}, eliminating dual-write inconsistencies.</li>
 *   <li><b>Horizontal Scalability:</b> Uses {@code FOR UPDATE SKIP LOCKED} when polling unpublished
 *       events so multiple {@code clearing-shell} instances can relay messages concurrently without
 *       row contention or duplicate sends.</li>
 * </ul>
 */
@Repository
public class OutboxRepository {

    private static final TypeReference<Map<String, String>> HEADERS_TYPE_REF = new TypeReference<>() {};

    private final JdbcClient jdbcClient;
    private final ObjectMapper objectMapper;

    public OutboxRepository(JdbcClient jdbcClient, ObjectMapper objectMapper) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    /**
     * Immutable projection of an unpublished row in {@code outbox_events}.
     */
    public record OutboxEvent(
        UUID eventId,
        UUID aggregateId,
        String topic,
        String partitionKey,
        Map<String, String> headers,
        String payloadXml
    ) {}

    /**
     * Persists a new outbound event into {@code outbox_events} within the caller's active
     * database transaction.
     *
     * @param aggregateId  originating payment UUID ({@code payment_id})
     * @param topic        target Kafka topic name (e.g., {@code clearing.iso20022.pacs002.outbound})
     * @param partitionKey Kafka partition routing key (debtor IBAN or message ID)
     * @param headers      mandatory AsyncAPI correlation headers ({@code X-Original-Message-Id}, {@code X-UETR}, etc.)
     * @param payloadXml   XSD-validated ISO 20022 {@code pacs.002.001.10} XML string
     * @return generated {@code event_id}
     */
    public UUID enqueueEvent(
            UUID aggregateId,
            String topic,
            String partitionKey,
            Map<String, String> headers,
            String payloadXml) {

        Objects.requireNonNull(aggregateId, "aggregateId must not be null");
        Objects.requireNonNull(topic, "topic must not be null");
        Objects.requireNonNull(partitionKey, "partitionKey must not be null");
        Objects.requireNonNull(headers, "headers must not be null");
        Objects.requireNonNull(payloadXml, "payloadXml must not be null");

        String headersJson = serializeHeaders(headers);

        return jdbcClient.sql("""
            INSERT INTO outbox_events (
                aggregate_id,
                topic,
                partition_key,
                headers_json,
                payload_xml
            )
            VALUES (
                :aggregateId,
                :topic,
                :partitionKey,
                CAST(:headersJson AS JSONB),
                :payloadXml
            )
            RETURNING event_id
            """)
            .param("aggregateId", aggregateId)
            .param("topic", topic)
            .param("partitionKey", partitionKey)
            .param("headersJson", headersJson)
            .param("payloadXml", payloadXml)
            .query(UUID.class)
            .single();
    }

    /**
     * Fetches and row-locks up to {@code batchSize} oldest unpublished outbox events using
     * {@code FOR UPDATE SKIP LOCKED} for non-blocking multi-instance polling.
     *
     * @param batchSize maximum number of outbox events to claim in a single relay tick
     * @return ordered list of unpublished {@link OutboxEvent} records
     */
    public List<OutboxEvent> lockNextUnpublishedBatch(int batchSize) {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize must be strictly positive");
        }

        return jdbcClient.sql("""
            SELECT event_id,
                   aggregate_id,
                   topic,
                   partition_key,
                   headers_json::text AS headers_text,
                   payload_xml
              FROM outbox_events
             WHERE published = FALSE
             ORDER BY created_at ASC
             LIMIT :batchSize
               FOR UPDATE SKIP LOCKED
            """)
            .param("batchSize", batchSize)
            .query(this::mapOutboxEvent)
            .list();
    }

    /**
     * Marks an outbox event as published after synchronous Kafka broker acknowledgment.
     *
     * @param eventId unique identifier of the published outbox event
     */
    public void markPublished(UUID eventId) {
        Objects.requireNonNull(eventId, "eventId must not be null");

        jdbcClient.sql("""
            UPDATE outbox_events
               SET published = TRUE
             WHERE event_id = :eventId
            """)
            .param("eventId", eventId)
            .update();
    }

    private String serializeHeaders(Map<String, String> headers) {
        try {
            return objectMapper.writeValueAsString(headers);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize outbox headers to JSONB", e);
        }
    }

    private OutboxEvent mapOutboxEvent(ResultSet rs, int rowNum) throws SQLException {
        String rawHeadersJson = rs.getString("headers_text");
        Map<String, String> headers;
        try {
            headers = objectMapper.readValue(rawHeadersJson, HEADERS_TYPE_REF);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to deserialize outbox headers_json column", e);
        }

        return new OutboxEvent(
            rs.getObject("event_id", UUID.class),
            rs.getObject("aggregate_id", UUID.class),
            rs.getString("topic"),
            rs.getString("partition_key"),
            headers,
            rs.getString("payload_xml")
        );
    }
}
