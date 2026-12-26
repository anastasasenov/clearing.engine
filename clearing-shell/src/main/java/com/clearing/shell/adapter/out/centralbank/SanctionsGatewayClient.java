package com.clearing.shell.adapter.out.centralbank;

import com.clearing.core.domain.PaymentInstruction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Outgoing synchronous HTTP client adapter communicating with the external
 * AML / Sanctions Screening Gateway ({@code POST /sanctions/screen}).
 *
 * <p>Conforms strictly to {@code contracts/openapi-centralbank-gateway.yaml}:
 * <ul>
 *   <li><b>Pure Data Extraction:</b> Translates external HTTP responses into an immutable
 *       {@code Set<String>} of sanctioned IBANs to pass into the Functional Core
 *       ({@code ClearingEngine}), keeping all compliance decision logic inside {@code clearing-core}.</li>
 *   <li><b>Fail-Closed Regulatory Policy:</b> Any HTTP 5xx, timeout, or malformed response throws
 *       {@link SanctionsGatewayUnavailableException}, halting processing rather than allowing
 *       unscreened funds to clear.</li>
 * </ul>
 */
@Component
public class SanctionsGatewayClient {

    private static final Logger log = LoggerFactory.getLogger(SanctionsGatewayClient.class);

    public static final String HEADER_TRACE_ID = "X-Trace-Id";
    private static final String DEFAULT_TRACE_ID = "00000000000000000000000000000000";

    private final RestClient restClient;

    public SanctionsGatewayClient(
            RestClient.Builder restClientBuilder,
            @Value("${clearing.centralbank.base-url:http://localhost:8089/api/v1}") String baseUrl) {
        Objects.requireNonNull(restClientBuilder, "restClientBuilder must not be null");
        Objects.requireNonNull(baseUrl, "baseUrl must not be null");
        this.restClient = restClientBuilder
            .baseUrl(baseUrl)
            .build();
    }

    /**
     * Screens the debtor and creditor parties of a {@link PaymentInstruction} against
     * OFAC, EU Consolidated, and UN Security Council watchlists.
     *
     * @param instruction normalized ISO 20022 payment instruction
     * @param traceId     W3C 128-bit correlation trace ID
     * @return immutable set of matched canonical uppercase IBANs (empty set if clean)
     * @throws SanctionsGatewayUnavailableException if the external sanctions registry fails or times out
     */
    public Set<String> fetchSanctionedIbansForInstruction(
            PaymentInstruction instruction,
            String traceId) {

        Objects.requireNonNull(instruction, "instruction must not be null");

        // If either IBAN is missing, SanctionsEvaluator in clearing-core will fail-closed with RR04
        if (instruction.debtorIban() == null || instruction.debtorIban().isBlank()
                || instruction.creditorIban() == null || instruction.creditorIban().isBlank()) {
            return Set.of();
        }

        String effectiveTraceId = (traceId != null && traceId.matches("^[0-9a-f]{32}$"))
            ? traceId
            : DEFAULT_TRACE_ID;

        String canonicalDebtorIban = normalizeIban(instruction.debtorIban());
        String canonicalCreditorIban = normalizeIban(instruction.creditorIban());

        SanctionsScreenRequestDto requestBody = new SanctionsScreenRequestDto(
            instruction.uetr(),
            instruction.debtorName(),
            canonicalDebtorIban,
            instruction.creditorName(),
            canonicalCreditorIban
        );

        try {
            SanctionsScreenResponseDto response = restClient.post()
                .uri("/sanctions/screen")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .header(HEADER_TRACE_ID, effectiveTraceId)
                .body(requestBody)
                .retrieve()
                .body(SanctionsScreenResponseDto.class);

            if (response == null) {
                throw new SanctionsGatewayUnavailableException(
                    "Sanctions screening gateway returned empty response for UETR: " + instruction.uetr(),
                    null
                );
            }

            if (response.hit()) {
                log.warn(
                    "Positive AML/Sanctions watchlist hit detected [uetr={}, matchedLists={}, reasonCode={}]",
                    response.uetr(),
                    response.matchedLists(),
                    response.reasonCode()
                );
                // Return both party IBANs in the sanctioned set so ClearingEngine deterministically triggers RR04
                return Set.of(canonicalDebtorIban, canonicalCreditorIban);
            }

            log.debug("Sanctions screening passed cleanly [uetr={}]", response.uetr());
            return Set.of();

        } catch (RestClientException ex) {
            throw new SanctionsGatewayUnavailableException(
                "Sanctions screening gateway unavailable for UETR " + instruction.uetr() + " (fail-closed policy)",
                ex
            );
        }
    }

    private String normalizeIban(String rawIban) {
        return rawIban.replaceAll("\\s+", "").toUpperCase(Locale.ROOT);
    }

    /**
     * Unchecked infrastructure exception enforcing fail-closed compliance behavior
     * when the external sanctions screening gateway is unreachable or returns errors.
     */
    public static class SanctionsGatewayUnavailableException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public SanctionsGatewayUnavailableException(String message) {
            super(message);
        }

        public SanctionsGatewayUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }
//     public static final class SanctionsGatewayUnavailableException extends RuntimeException {
//         public SanctionsGatewayUnavailableException(String message, Throwable cause) {
//             super(message, cause);
//         }
//     }

    /**
     * OpenAPI 3.1.0 {@code SanctionsScreenRequest} payload DTO.
     */
    record SanctionsScreenRequestDto(
        UUID uetr,
        String debtorName,
        String debtorIban,
        String creditorName,
        String creditorIban
    ) {}

    /**
     * OpenAPI 3.1.0 {@code SanctionsScreenResponse} payload DTO.
     */
    record SanctionsScreenResponseDto(
        UUID uetr,
        boolean hit,
        List<String> matchedLists,
        String reasonCode,
        Instant screenedAt
    ) {}
}
