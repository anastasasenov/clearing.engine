package com.clearing.shell.adapter.out.kafka;

import com.clearing.shell.adapter.out.persistence.OutboxRepository;
import com.clearing.shell.adapter.out.persistence.OutboxRepository.OutboxEvent;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Scheduled Transactional Outbox relay publishing outbound ISO 20022 {@code pacs.002.001.10}
 * status reports from PostgreSQL ({@code outbox_events}) to Apache Kafka.
 *
 * <p>Delivery guarantees:
 * <ul>
 *   <li><b>Zero Message Loss:</b> Events are claimed inside a local JDBC transaction using
 *       {@code FOR UPDATE SKIP LOCKED} and marked {@code published = TRUE} only after synchronous
 *       Kafka broker acknowledgment.</li>
 *   <li><b>AsyncAPI 3.0.0 Compliance:</b> Reconstructs all correlation and status headers
 *       ({@code X-Original-Message-Id}, {@code X-UETR}, {@code X-Clearing-Status},
 *       {@code X-Iso-Reason-Code}, {@code X-Trace-Id}) as UTF-8 Kafka record headers.</li>
 * </ul>
 */
@Component
public class OutboxKafkaRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxKafkaRelay.class);
    private static final long KAFKA_SEND_TIMEOUT_SECONDS = 10L;

    private final OutboxRepository outboxRepository;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final int batchSize;

    public OutboxKafkaRelay(
            OutboxRepository outboxRepository,
            KafkaTemplate<String, String> kafkaTemplate,
            @Value("${clearing.outbox.batch-size:100}") int batchSize) {
        this.outboxRepository = Objects.requireNonNull(outboxRepository, "outboxRepository must not be null");
        this.kafkaTemplate = Objects.requireNonNull(kafkaTemplate, "kafkaTemplate must not be null");
        if (batchSize <= 0) {
            throw new IllegalArgumentException("clearing.outbox.batch-size must be strictly positive");
        }
        this.batchSize = batchSize;
    }

    /**
     * Polls and publishes the next batch of unpublished outbox events.
     *
     * <p>Executed on a fixed delay configured by {@code clearing.outbox.poll-interval-ms}
     * (defaulting to 100ms for low-latency clearing status reporting).</p>
     */
    @Scheduled(fixedDelayString = "${clearing.outbox.poll-interval-ms:100}")
    @Transactional
    public void relayPendingOutboxEvents() {
        List<OutboxEvent> batch = outboxRepository.lockNextUnpublishedBatch(batchSize);
        if (batch.isEmpty()) {
            return;
        }

        for (OutboxEvent event : batch) {
            publishSingleEvent(event);
            outboxRepository.markPublished(event.eventId());
        }

        log.debug("Relayed {} outbox status report(s) to Kafka", batch.size());
    }

    private void publishSingleEvent(OutboxEvent event) {
        ProducerRecord<String, String> producerRecord = new ProducerRecord<>(
            event.topic(),
            null,
            event.partitionKey(),
            event.payloadXml()
        );

        for (Map.Entry<String, String> header : event.headers().entrySet()) {
            if (header.getValue() != null) {
                producerRecord.headers().add(
                    new RecordHeader(header.getKey(), header.getValue().getBytes(StandardCharsets.UTF_8))
                );
            }
        }

        try {
            kafkaTemplate.send(producerRecord).get(KAFKA_SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            log.info(
                "Published outbound pacs.002 status report [eventId={}, aggregateId={}, topic={}]",
                event.eventId(),
                event.aggregateId(),
                event.topic()
            );
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while publishing outbox event: " + event.eventId(), e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException(
                "Failed to obtain Kafka broker acknowledgment for outbox event: " + event.eventId(), e
            );
        }
    }
}
