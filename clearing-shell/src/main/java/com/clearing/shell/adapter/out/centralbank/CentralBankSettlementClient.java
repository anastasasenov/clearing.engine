package com.clearing.shell.adapter.out.centralbank;

import com.clearing.core.domain.IsoReasonCode;
import com.clearing.core.domain.PaymentInstruction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;

/**
 * Outgoing synchronous HTTP client adapter communicating with the Central Bank
 * RTGS / SEPA Settlement Gateway ({@code POST /settlements}).
 *
 * <p>Conforms strictly to {@code contracts/openapi-centralbank-gateway.yaml}:
 * <ul>
 *   <li><b>Exact Decimal String Encoding:</b> Serializes {@code settlementAmount} via
 *       {@link BigDecimal#toPlainString()} to eliminate IEEE 754 floating-point drift.</li>
 *   <li><b>End-to-End Idempotency:</b> Propagates the ISO 20022 {@code UETR} in the
 *       {@code Idempotency-Key} HTTP header so network retries never trigger duplicate settlements.</li>
 *   <li><b>Exhaustive Response Mapping:</b> Maps gateway outcomes into a sealed algebraic
 *       {@link SettlementGatewayOutcome} without embedding business rules in the shell.</li>
 * </ul>
 */
@Component
public class CentralBankSettlementClient {

    private static final Logger log = LoggerFactory.getLogger(CentralBankSettlementClient.class);

    public static final String HEADER_IDEMPOTENCY_KEY = "Idempotency-Key";
    public static final String HEADER_TRACE_ID = "X-Trace-Id";
    private static final String DEFAULT_TRACE_ID = "00000000000000000000000000000000";

    private final RestClient restClient;

    public CentralBankSettlementClient(
            RestClient.Builder restClientBuilder,
            @Value("${clearing.centralbank.base-url:http://localhost:8089/api/v1}") String baseUrl) {
        Objects.requireNonNull(restClientBuilder, "restClientBuilder must not be null");
        Objects.requireNonNull(baseUrl, "baseUrl must not be null");
        this.restClient = restClientBuilder
            .baseUrl(baseUrl)
            .build();
    }

    /**
     * Submits a cleared, funds-reserved {@link PaymentInstruction} to the Central Bank
     * for final interbank settlement.
     *
     * @param instruction      cleared ISO 20022 payment instruction
     * @param normalizedAmount currency-scaled principal amount ({@code HALF_EVEN})
     * @param traceId          W3C 128-bit correlation trace ID
     * @return algebraic {@link SettlementGatewayOutcome}
     */
    public SettlementGatewayOutcome submitSettlement(
            PaymentInstruction instruction,
            BigDecimal normalizedAmount,
            String traceId) {

        Objects.requireNonNull(instruction, "instruction must not be null");
        Objects.requireNonNull(normalizedAmount, "normalizedAmount must not be null");

        String effectiveTraceId = (traceId != null && traceId.matches("^[0-9a-f]{32}$"))
            ? traceId
            : DEFAULT_TRACE_ID;

        SettlementRequestDto requestBody = new SettlementRequestDto(
            instruction.messageId(),
            instruction.endToEndId(),
            instruction.uetr(),
            instruction.debtorBic(),
            instruction.debtorIban(),
            instruction.creditorBic(),
            instruction.creditorIban(),
            normalizedAmount.toPlainString(),
            instruction.currency(),
            instruction.valueDate()
        );

        try {
            SettlementResponseDto response = restClient.post()
                .uri("/settlements")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .header(HEADER_IDEMPOTENCY_KEY, instruction.uetr().toString())
                .header(HEADER_TRACE_ID, effectiveTraceId)
                .body(requestBody)
                .retrieve()
                .body(SettlementResponseDto.class);

            if (response == null || response.status() == null) {
                throw new IllegalStateException(
                    "Central Bank gateway returned empty settlement response for UETR: " + instruction.uetr()
                );
            }

            if ("ACCP".equals(response.status())) {
                log.info(
                    "Central Bank confirmed settlement finality (ACCP) [uetr={}, settledAt={}]",
                    response.uetr(),
                    response.settledAt()
                );
                return new SettlementGatewayOutcome.Accepted(response.uetr(), response.settledAt());
            }

            IsoReasonCode reasonCode = (response.reasonCode() != null)
                ? IsoReasonCode.valueOf(response.reasonCode())
                : IsoReasonCode.FF01;

            String description = (response.reasonDescription() != null && !response.reasonDescription().isBlank())
                ? response.reasonDescription()
                : reasonCode.standardDescription();

            log.warn(
                "Central Bank rejected settlement (RJCT) [uetr={}, reasonCode={}, description={}]",
                response.uetr(),
                reasonCode,
                description
            );
            return new SettlementGatewayOutcome.Rejected(response.uetr(), reasonCode, description);

        } catch (RestClientResponseException ex) {
            int statusCode = ex.getStatusCode().value();
            if (statusCode == 400 || statusCode == 422) {
                log.warn(
                    "Central Bank gateway rejected settlement request with HTTP {} [uetr={}, body={}]",
                    statusCode,
                    instruction.uetr(),
                    ex.getResponseBodyAsString()
                );
                return new SettlementGatewayOutcome.Rejected(
                    instruction.uetr(),
                    IsoReasonCode.FF01,
                    "Central Bank gateway validation rejection (HTTP " + statusCode + ")"
                );
            }
            throw new CentralBankGatewayUnavailableException(
                "Central Bank settlement gateway HTTP error " + statusCode + " for UETR " + instruction.uetr(),
                ex
            );
        } catch (RestClientException ex) {
            throw new CentralBankGatewayUnavailableException(
                "Central Bank settlement gateway unreachable for UETR " + instruction.uetr(),
                ex
            );
        }
    }

    /**
     * Exhaustive algebraic outcome of a Central Bank settlement submission.
     */
    public sealed interface SettlementGatewayOutcome permits
        SettlementGatewayOutcome.Accepted,
        SettlementGatewayOutcome.Rejected {

        record Accepted(UUID uetr, Instant settledAt) implements SettlementGatewayOutcome {}

        record Rejected(UUID uetr, IsoReasonCode reasonCode, String reasonDescription)
            implements SettlementGatewayOutcome {}
    }

    /**
     * Unchecked infrastructure exception signaling transient Central Bank unavailability (503 / timeout)
     * so Kafka consumer retry / backoff policies can re-attempt delivery safely.
     */
    public static class CentralBankGatewayUnavailableException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public CentralBankGatewayUnavailableException(String message) {
            super(message);
        }

        public CentralBankGatewayUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }
//     public static final class CentralBankGatewayUnavailableException extends RuntimeException {
//         public CentralBankGatewayUnavailableException(String message, Throwable cause) {
//             super(message, cause);
//         }
//     }

    /**
     * OpenAPI 3.1.0 {@code SettlementRequest} payload DTO.
     */
    record SettlementRequestDto(
        String messageId,
        String endToEndId,
        UUID uetr,
        String debtorBic,
        String debtorIban,
        String creditorBic,
        String creditorIban,
        String settlementAmount,
        String currency,
        LocalDate valueDate
    ) {}

    /**
     * OpenAPI 3.1.0 {@code SettlementResponse} payload DTO.
     */
    record SettlementResponseDto(
        UUID uetr,
        String status,
        String reasonCode,
        String reasonDescription,
        Instant settledAt
    ) {}
}
