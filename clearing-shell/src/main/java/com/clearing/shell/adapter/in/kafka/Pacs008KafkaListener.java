package com.clearing.shell.adapter.in.kafka;

import com.clearing.core.domain.IsoReasonCode;
import com.clearing.core.iso20022.Iso20022Pacs008Parser;
import com.clearing.core.iso20022.Iso20022Pacs008Parser.ParseResult;
import com.clearing.shell.orchestration.PaymentOrchestrator;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;

/**
 * Inbound Apache Kafka driving adapter for ISO 20022 {@code pacs.008.001.08}
 * interbank credit transfers.
 *
 * <p>Conforms strictly to {@code contracts/asyncapi-kafka-contracts.yaml}:
 * <ul>
 *   <li>Extracts mandatory correlation headers ({@code X-Message-Id}, {@code X-UETR}, {@code X-Trace-Id})
 *       and binds them to SLF4J {@link MDC} for end-to-end distributed tracing.</li>
 *   <li>Validates raw XML payloads via {@link Iso20022Pacs008Parser}.</li>
 *   <li>Routes malformed or XSD-invalid payloads ({@link IsoReasonCode#FF01}) to the Dead Letter
 *       Queue ({@code clearing.iso20022.dlq}) so poison-pill messages never stall partition consumption.</li>
 *   <li>Delegates valid instructions to {@link PaymentOrchestrator} and commits the Kafka offset
 *       only after atomic database persistence succeeds.</li>
 * </ul>
 */
@Component
public class Pacs008KafkaListener {

    private static final Logger log = LoggerFactory.getLogger(Pacs008KafkaListener.class);

    public static final String HEADER_MESSAGE_ID = "X-Message-Id";
    public static final String HEADER_UETR = "X-UETR";
    public static final String HEADER_TRACE_ID = "X-Trace-Id";

    private final Iso20022Pacs008Parser pacs008Parser;
    private final PaymentOrchestrator paymentOrchestrator;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final String dlqTopic;

    public Pacs008KafkaListener(
            Iso20022Pacs008Parser pacs008Parser,
            PaymentOrchestrator paymentOrchestrator,
            KafkaTemplate<String, String> kafkaTemplate,
            ObjectMapper objectMapper,
            Clock clock,
            @Value("${clearing.kafka.topics.dlq:clearing.iso20022.dlq}") String dlqTopic) {
        this.pacs008Parser = Objects.requireNonNull(pacs008Parser, "pacs008Parser must not be null");
        this.paymentOrchestrator = Objects.requireNonNull(paymentOrchestrator, "paymentOrchestrator must not be null");
        this.kafkaTemplate = Objects.requireNonNull(kafkaTemplate, "kafkaTemplate must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.dlqTopic = Objects.requireNonNull(dlqTopic, "dlqTopic must not be null");
    }

    /**
     * Consumes a single {@code pacs.008.001.08} record from {@code clearing.iso20022.pacs008.inbound}.
     *
     * @param record         inbound Kafka consumer record carrying raw XML payload and headers
     * @param acknowledgment manual offset acknowledgment handle
     */
    @KafkaListener(
        topics = "${clearing.kafka.topics.inbound:clearing.iso20022.pacs008.inbound}",
        groupId = "${spring.kafka.consumer.group-id:clearing-engine-consumer-group}"
    )
    public void onPacs008Message(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
        String headerMsgId = extractHeader(record, HEADER_MESSAGE_ID);
        String headerUetr = extractHeader(record, HEADER_UETR);
        String headerTraceId = extractHeader(record, HEADER_TRACE_ID);

        MDC.put("msgId", headerMsgId != null ? headerMsgId : "UNKNOWN");
        MDC.put("uetr", headerUetr != null ? headerUetr : "UNKNOWN");
        MDC.put("traceId", headerTraceId != null ? headerTraceId : "UNKNOWN");

        try {
            String rawXml = record.value();
            ParseResult parseResult = pacs008Parser.parseAndValidate(rawXml);

            switch (parseResult) {
                case ParseResult.Valid valid -> {
                    log.info(
                        "Received valid ISO 20022 pacs.008 instruction [msgId={}, uetr={}, partition={}, offset={}]",
                        valid.instruction().messageId(),
                        valid.instruction().uetr(),
                        record.partition(),
                        record.offset()
                    );
                    paymentOrchestrator.processInboundPayment(valid.instruction(), rawXml, headerTraceId);
                }
                case ParseResult.Invalid invalid -> {
                    log.warn(
                        "Rejected malformed pacs.008 payload with {} [partition={}, offset={}, reason={}]",
                        invalid.reasonCode(),
                        record.partition(),
                        record.offset(),
                        invalid.errorMessage()
                    );
                    publishToDeadLetterQueue(record, invalid.reasonCode(), invalid.errorMessage());
                }
            }

            acknowledgment.acknowledge();
        } finally {
            MDC.clear();
        }
    }

    private void publishToDeadLetterQueue(
            ConsumerRecord<String, String> record,
            IsoReasonCode reasonCode,
            String errorMessage) {
        DeadLetterEnvelope envelope = new DeadLetterEnvelope(
            record.topic(),
            record.partition(),
            record.offset(),
            reasonCode.name(),
            errorMessage,
            Instant.now(clock),
            record.value()
        );

        try {
            String jsonPayload = objectMapper.writeValueAsString(envelope);
            kafkaTemplate.send(dlqTopic, record.key(), jsonPayload).join();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize DeadLetterEnvelope to JSON", e);
        }
    }

    private String extractHeader(ConsumerRecord<String, String> record, String headerName) {
        Header header = record.headers().lastHeader(headerName);
        if (header == null || header.value() == null) {
            return null;
        }
        return new String(header.value(), StandardCharsets.UTF_8);
    }

    /**
     * JSON structure matching {@code DeadLetterMessage} in {@code asyncapi-kafka-contracts.yaml}.
     */
    record DeadLetterEnvelope(
        String originalTopic,
        int partition,
        long offset,
        String reasonCode,
        String errorMessage,
        Instant failedAt,
        String rawPayload
    ) {}
}
