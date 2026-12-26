package com.clearing.shell.e2e;

import com.clearing.shell.ClearingApplication;
import com.github.tomakehurst.wiremock.WireMockServer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.testcontainers.kafka.ConfluentKafkaContainer;
import org.testcontainers.utility.DockerImageName;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Full End-to-End integration test suite verifying the Imperative Shell
 * wired to the pure Functional Core against real containerized infrastructure:
 * <ul>
 *   <li><b>PostgreSQL 16 (Testcontainers):</b> Flyway migrations, optimistic locking,
 *       append-only ledger immutability trigger, and Transactional Outbox.</li>
 *   <li><b>Apache Kafka (Testcontainers):</b> Inbound {@code pacs.008}, outbound
 *       {@code pacs.002} via Outbox relay, and Dead Letter Queue routing.</li>
 *   <li><b>WireMock:</b> Central Bank RTGS settlement and OFAC/EU sanctions gateways.</li>
 * </ul>
 */
@SpringBootTest(classes = ClearingApplication.class)
@Testcontainers
class ClearingEndToEndIT {

    private static final String INBOUND_TOPIC = "clearing.iso20022.pacs008.inbound";
    private static final String OUTBOUND_TOPIC = "clearing.iso20022.pacs002.outbound";
    private static final String DLQ_TOPIC = "clearing.iso20022.dlq";

    private static final String DEBTOR_IBAN = "BG80BNBG96611020345678";
    private static final String CREDITOR_IBAN = "BG18RZBB91550123456789";

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
        new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
            .withDatabaseName("clearing_db")
            .withUsername("clearing_app")
            .withPassword("clearing_secret");

    private static final DockerImageName KAFKA_IMAGE = DockerImageName
        .parse("confluentinc/cp-kafka:7.6.1")
        .asCompatibleSubstituteFor("apache/kafka");

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(KAFKA_IMAGE);

    static final WireMockServer CENTRAL_BANK_WIREMOCK =
        new WireMockServer(wireMockConfig().dynamicPort());

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @BeforeAll
    static void startInfrastructure() {
        if (!POSTGRES.isRunning()) {
            POSTGRES.start();
        }
        if (!KAFKA.isRunning()) {
            KAFKA.start();
        }
        if (!CENTRAL_BANK_WIREMOCK.isRunning()) {
            CENTRAL_BANK_WIREMOCK.start();
        }
    }

    @AfterAll
    static void stopWireMock() {
        CENTRAL_BANK_WIREMOCK.stop();
    }

    @DynamicPropertySource
    static void registerDynamicProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add(
            "clearing.centralbank.base-url",
            () -> "http://localhost:" + CENTRAL_BANK_WIREMOCK.port() + "/api/v1"
        );
    }

    @BeforeEach
    void resetState() {
        CENTRAL_BANK_WIREMOCK.resetAll();

        jdbcClient.sql("TRUNCATE TABLE outbox_events, ledger_entries, payment_instructions, participant_accounts CASCADE")
            .update();

        jdbcClient.sql("""
            INSERT INTO participant_accounts (iban, bic, currency, available_balance, reserved_balance, status)
            VALUES (:debtorIban, 'BNBGBGSF', 'EUR', 50000.0000, 0.0000, 'ACTIVE'),
                   (:creditorIban, 'UNCRBGSF', 'EUR', 1000.0000, 0.0000, 'ACTIVE')
            """)
            .param("debtorIban", DEBTOR_IBAN)
            .param("creditorIban", CREDITOR_IBAN)
            .update();
    }

    @Test
    @DisplayName("End-to-End Happy Path: pacs.008 -> Sanctions -> Central Bank ACCP -> Double-Entry Ledger -> pacs.002")
    void shouldProcessValidPacs008ToFinalSettlementAndEmitPacs002() {
        UUID uetr = UUID.fromString("97ed4827-7b6f-4491-a06f-b548d5a7512d");
        String msgId = "MSG-20261217-00001";
        String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";

        stubCleanSanctions(uetr);
        stubAcceptedSettlement(uetr);

        String validPacs008Xml = buildPacs008Xml(msgId, uetr, "10000.00", "EUR");
        sendInboundKafkaMessage(DEBTOR_IBAN, msgId, uetr, traceId, validPacs008Xml);

        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            String state = jdbcClient.sql("SELECT current_state FROM payment_instructions WHERE uetr = :uetr")
                .param("uetr", uetr)
                .query(String.class)
                .single();
            assertEquals("SETTLED", state);
        });

        BigDecimal debtorBalance = jdbcClient.sql("SELECT available_balance FROM participant_accounts WHERE iban = :iban")
            .param("iban", DEBTOR_IBAN)
            .query(BigDecimal.class)
            .single();
        BigDecimal debtorReserved = jdbcClient.sql("SELECT reserved_balance FROM participant_accounts WHERE iban = :iban")
            .param("iban", DEBTOR_IBAN)
            .query(BigDecimal.class)
            .single();
        BigDecimal creditorBalance = jdbcClient.sql("SELECT available_balance FROM participant_accounts WHERE iban = :iban")
            .param("iban", CREDITOR_IBAN)
            .query(BigDecimal.class)
            .single();

        assertEqualsByValue(new BigDecimal("39990.0000"), debtorBalance);
        assertEqualsByValue(BigDecimal.ZERO, debtorReserved);
        assertEqualsByValue(new BigDecimal("11000.0000"), creditorBalance);

        Integer ledgerCount = jdbcClient.sql("SELECT COUNT(*) FROM ledger_entries")
            .query(Integer.class)
            .single();
        assertEquals(3, ledgerCount);

        assertThrows(DataAccessException.class, () ->
            jdbcClient.sql("UPDATE ledger_entries SET amount = 999999.00").update()
        );
        assertThrows(DataAccessException.class, () ->
            jdbcClient.sql("DELETE FROM ledger_entries").update()
        );

        ConsumerRecord<String, String> outboundRecord = pollRecordByUetr(OUTBOUND_TOPIC, uetr, Duration.ofSeconds(15));
        assertNotNull(outboundRecord);
        assertEquals("ACCP", headerValue(outboundRecord, "X-Clearing-Status"));
        assertEquals(uetr.toString(), headerValue(outboundRecord, "X-UETR"));
        assertTrue(outboundRecord.value().contains("<TxSts>ACCP</TxSts>"));
        assertTrue(outboundRecord.value().contains("<OrgnlUETR>" + uetr + "</OrgnlUETR>"));

        // Verify idempotency on duplicate UETR
        sendInboundKafkaMessage(DEBTOR_IBAN, msgId, uetr, traceId, validPacs008Xml);
        await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(3)).untilAsserted(() -> {
            CENTRAL_BANK_WIREMOCK.verify(1, postRequestedFor(urlEqualTo("/api/v1/settlements")));
            BigDecimal unchangedBalance = jdbcClient.sql("SELECT available_balance FROM participant_accounts WHERE iban = :iban")
                .param("iban", DEBTOR_IBAN)
                .query(BigDecimal.class)
                .single();
            assertEqualsByValue(new BigDecimal("39990.0000"), unchangedBalance);
        });
    }

    @Test
    @DisplayName("Central Bank Rejection (AC04) releases reserved funds and emits RJCT pacs.002")
    void shouldReleaseReservedFundsWhenCentralBankRejectsSettlement() {
        UUID uetr = UUID.fromString("11111111-2222-4333-8444-555555555555");
        String msgId = "MSG-20261217-00002";
        String traceId = "abcdef0123456789abcdef0123456789";

        stubCleanSanctions(uetr);
        CENTRAL_BANK_WIREMOCK.stubFor(post(urlEqualTo("/api/v1/settlements"))
            .willReturn(aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("""
                    {
                      "uetr": "%s",
                      "status": "RJCT",
                      "reasonCode": "AC04",
                      "reasonDescription": "Creditor account number is closed",
                      "settledAt": "2026-12-17T09:00:01.000Z"
                    }
                    """.formatted(uetr))));

        String validPacs008Xml = buildPacs008Xml(msgId, uetr, "500.00", "EUR");
        sendInboundKafkaMessage(DEBTOR_IBAN, msgId, uetr, traceId, validPacs008Xml);

        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            String state = jdbcClient.sql("SELECT current_state FROM payment_instructions WHERE uetr = :uetr")
                .param("uetr", uetr)
                .query(String.class)
                .single();
            assertEquals("REJECTED", state);
        });

        BigDecimal debtorBalance = jdbcClient.sql("SELECT available_balance FROM participant_accounts WHERE iban = :iban")
            .param("iban", DEBTOR_IBAN)
            .query(BigDecimal.class)
            .single();
        BigDecimal debtorReserved = jdbcClient.sql("SELECT reserved_balance FROM participant_accounts WHERE iban = :iban")
            .param("iban", DEBTOR_IBAN)
            .query(BigDecimal.class)
            .single();

        assertEqualsByValue(new BigDecimal("50000.0000"), debtorBalance);
        assertEqualsByValue(BigDecimal.ZERO, debtorReserved);

        ConsumerRecord<String, String> outboundRecord = pollRecordByUetr(OUTBOUND_TOPIC, uetr, Duration.ofSeconds(15));
        assertNotNull(outboundRecord);
        assertEquals("RJCT", headerValue(outboundRecord, "X-Clearing-Status"));
        assertEquals("AC04", headerValue(outboundRecord, "X-Iso-Reason-Code"));
        assertTrue(outboundRecord.value().contains("RJCT"));
        assertTrue(outboundRecord.value().contains("AC04"));
    }

    @Test
    @DisplayName("Invalid XML payload (XSD violation) routes to Dead Letter Queue with FF01")
    void shouldRouteInvalidXmlToDeadLetterQueue() {
        UUID uetr = UUID.fromString("99999999-8888-4777-8666-555555555555");
        String malformedXml = "<Document xmlns=\"urn:iso:std:iso:20022:tech:xsd:pacs.008.001.08\">";

        sendInboundKafkaMessage(DEBTOR_IBAN, "MSG-INVALID-01", uetr, "11111111111111111111111111111111", malformedXml);

        ConsumerRecord<String, String> dlqRecord = pollRecordByUetr(DLQ_TOPIC, uetr, Duration.ofSeconds(15));
        assertNotNull(dlqRecord);
        assertTrue(dlqRecord.value().contains("\"reasonCode\"") && dlqRecord.value().contains("FF01"));
        assertTrue(dlqRecord.value().contains("XSD validation failed"));
    }

    // --- Helper Methods ---

    private void assertEqualsByValue(BigDecimal expected, BigDecimal actual) {
        assertNotNull(actual);
        assertEquals(0, expected.compareTo(actual),
            () -> "Expected numeric value " + expected + " but got " + actual);
    }

    private void stubCleanSanctions(UUID uetr) {
        CENTRAL_BANK_WIREMOCK.stubFor(post(urlEqualTo("/api/v1/sanctions/screen"))
            .willReturn(aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("""
                    {
                      "uetr": "%s",
                      "hit": false,
                      "matchedLists": [],
                      "reasonCode": null,
                      "screenedAt": "2026-12-17T09:00:00.200Z"
                    }
                    """.formatted(uetr))));
    }

    private void stubAcceptedSettlement(UUID uetr) {
        CENTRAL_BANK_WIREMOCK.stubFor(post(urlEqualTo("/api/v1/settlements"))
            .withHeader("Idempotency-Key", equalTo(uetr.toString()))
            .willReturn(aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("""
                    {
                      "uetr": "%s",
                      "status": "ACCP",
                      "reasonCode": null,
                      "reasonDescription": null,
                      "settledAt": "2026-12-17T09:00:01.000Z"
                    }
                    """.formatted(uetr))));
    }

    private void sendInboundKafkaMessage(
            String key,
            String msgId,
            UUID uetr,
            String traceId,
            String xmlPayload) {
        ProducerRecord<String, String> record = new ProducerRecord<>(INBOUND_TOPIC, key, xmlPayload);
        record.headers().add(new RecordHeader("X-Message-Id", msgId.getBytes(StandardCharsets.UTF_8)));
        record.headers().add(new RecordHeader("X-UETR", uetr.toString().getBytes(StandardCharsets.UTF_8)));
        record.headers().add(new RecordHeader("X-Trace-Id", traceId.getBytes(StandardCharsets.UTF_8)));
        kafkaTemplate.send(record).join();
    }

    private ConsumerRecord<String, String> pollRecordByUetr(String topic, UUID expectedUetr, Duration timeout) {
        Map<String, Object> props = Map.of(
            ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
            ConsumerConfig.GROUP_ID_CONFIG, "e2e-verifier-" + UUID.randomUUID(),
            ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
            ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
            ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class
        );
        AtomicReference<ConsumerRecord<String, String>> matched = new AtomicReference<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(List.of(topic));
            await().atMost(timeout).until(() -> {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(250));
                for (ConsumerRecord<String, String> record : records) {
                    if (expectedUetr.toString().equals(headerValue(record, "X-UETR"))) {
                        matched.set(record);
                        return true;
                    }
                }
                return false;
            });
        }
        return matched.get();
    }

    private String headerValue(ConsumerRecord<String, String> record, String key) {
        var header = record.headers().lastHeader(key);
        return header != null ? new String(header.value(), StandardCharsets.UTF_8) : null;
    }

    private String buildPacs008Xml(String msgId, UUID uetr, String amount, String currency) {
        return """
            <Document xmlns="urn:iso:std:iso:20022:tech:xsd:pacs.008.001.08">
              <FIToFICstmrCdtTrf>
                <GrpHdr>
                  <MsgId>%s</MsgId>
                  <CreDtTm>2026-12-17T09:00:00Z</CreDtTm>
                  <NbOfTxs>1</NbOfTxs>
                  <SttlmInf>
                    <SttlmMtd>CLRG</SttlmMtd>
                  </SttlmInf>
                </GrpHdr>
                <CdtTrfTxInf>
                  <PmtId>
                    <EndToEndId>E2E-%s</EndToEndId>
                    <UETR>%s</UETR>
                  </PmtId>
                  <IntrBkSttlmAmt Ccy="%s">%s</IntrBkSttlmAmt>
                  <IntrBkSttlmDt>2026-12-17</IntrBkSttlmDt>
                  <ChrgBr>SLEV</ChrgBr>
                  <Dbtr>
                    <Nm>Acme Corp Ltd</Nm>
                  </Dbtr>
                  <DbtrAcct>
                    <Id>
                      <Othr>
                        <Id>%s</Id>
                      </Othr>
                    </Id>
                  </DbtrAcct>
                  <DbtrAgt>
                    <FinInstnId>
                      <BICFI>BNBGBGSF</BICFI>
                    </FinInstnId>
                  </DbtrAgt>
                  <CdtrAgt>
                    <FinInstnId>
                      <BICFI>UNCRBGSF</BICFI>
                    </FinInstnId>
                  </CdtrAgt>
                  <Cdtr>
                    <Nm>Global Partners EOOD</Nm>
                  </Cdtr>
                  <CdtrAcct>
                    <Id>
                      <Othr>
                        <Id>%s</Id>
                      </Othr>
                    </Id>
                  </CdtrAcct>
                </CdtTrfTxInf>
              </FIToFICstmrCdtTrf>
            </Document>
            """.formatted(msgId, msgId, uetr, currency, amount, DEBTOR_IBAN, CREDITOR_IBAN);
    }
}

