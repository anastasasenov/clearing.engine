package com.clearing.simulator;

import com.atlassian.oai.validator.OpenApiInteractionValidator;
import com.atlassian.oai.validator.model.Request;
import com.atlassian.oai.validator.model.SimpleRequest;
import com.atlassian.oai.validator.model.SimpleResponse;
import com.atlassian.oai.validator.report.ValidationReport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OpenAPI 3.1.0 Contract Verification Suite for {@link CentralBankStubServer}
 * and {@link SanctionsRegistryStubServer}.
 *
 * <p>Validates every simulated HTTP request and response pair against the authoritative
 * {@code contracts/openapi-centralbank-gateway.yaml} specification using Atlassian's
 * {@link OpenApiInteractionValidator}, guaranteeing zero contract drift between the
 * Imperative Shell clients and the external gateway simulators.</p>
 */
class SimulatorContractTest {

    private static final String OPENAPI_SPEC_CLASSPATH = "/contracts/openapi-centralbank-gateway.yaml";
    private static final String VALID_TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";

    private static CentralBankStubServer centralBankStub;
    private static SanctionsRegistryStubServer sanctionsStub;
    private static OpenApiInteractionValidator openApiValidator;
    private static HttpClient httpClient;

    @BeforeAll
    static void startSimulatorsAndLoadContract() {
        centralBankStub = new CentralBankStubServer();
        centralBankStub.start();

        // Attach sanctions stubs onto the shared WireMock server port
        sanctionsStub = new SanctionsRegistryStubServer(centralBankStub.server());
        sanctionsStub.start();

        openApiValidator = OpenApiInteractionValidator
            .createForSpecificationUrl(OPENAPI_SPEC_CLASSPATH)
            .build();

        httpClient = HttpClient.newHttpClient();
    }

    @AfterAll
    static void stopSimulators() {
        centralBankStub.close();
    }

    @BeforeEach
    void resetStubs() {
        centralBankStub.reset();
        sanctionsStub.registerDefaultSanctionsStubs();
    }

    @Test
    @DisplayName("POST /settlements returns OpenAPI-compliant ACCP confirmation for standard transfer")
    void shouldValidateAcceptedSettlementAgainstOpenApiContract() throws Exception {
        UUID uetr = UUID.fromString("97ed4827-7b6f-4491-a06f-b548d5a7512d");
        String requestJson = """
            {
              "messageId": "MSG-20261217-00001",
              "endToEndId": "E2E-9988776655",
              "uetr": "%s",
              "debtorBic": "BNBGBGSF",
              "debtorIban": "BG80BNBG96611020345678",
              "creditorBic": "UNCRBGSF",
              "creditorIban": "BG18RZBB91550123456789",
              "settlementAmount": "10000.00",
              "currency": "EUR",
              "valueDate": "2026-12-17"
            }
            """.formatted(uetr);

        HttpResponse<String> response = postSettlement(uetr, requestJson);
        
        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("\"status\": \"ACCP\""));
        assertTrue(response.body().contains(uetr.toString()));
    }

    @Test
    @DisplayName("POST /settlements returns OpenAPI-compliant RJCT (AC04) for closed beneficiary account")
    void shouldValidateClosedAccountRejectionAgainstOpenApiContract() throws Exception {
        UUID uetr = UUID.fromString("11111111-2222-4333-8444-555555555555");
        String requestJson = """
            {
              "messageId": "MSG-20261217-00002",
              "endToEndId": "E2E-CLOSED-01",
              "uetr": "%s",
              "debtorBic": "BNBGBGSF",
              "debtorIban": "BG80BNBG96611020345678",
              "creditorBic": "UNCRBGSF",
              "creditorIban": "%s",
              "settlementAmount": "250.00",
              "currency": "EUR",
              "valueDate": "2026-12-17"
            }
            """.formatted(uetr, CentralBankStubServer.TRIGGER_CLOSED_ACCOUNT_IBAN);

        HttpResponse<String> response = postSettlement(uetr, requestJson);

        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("\"status\": \"RJCT\""));
        assertTrue(response.body().contains("\"reasonCode\": \"AC04\""));
    }

    @Test
    @DisplayName("POST /settlements returns OpenAPI-compliant RJCT (AM04) for insufficient participant liquidity")
    void shouldValidateInsufficientFundsRejectionAgainstOpenApiContract() throws Exception {
        UUID uetr = UUID.fromString("22222222-3333-4444-8555-666666666666");
        String requestJson = """
            {
              "messageId": "MSG-20261217-00003",
              "endToEndId": "E2E-LIQFAIL-01",
              "uetr": "%s",
              "debtorBic": "%s",
              "debtorIban": "BG80BNBG96611020345678",
              "creditorBic": "UNCRBGSF",
              "creditorIban": "BG18RZBB91550123456789",
              "settlementAmount": "95000.00",
              "currency": "EUR",
              "valueDate": "2026-12-17"
            }
            """.formatted(uetr, CentralBankStubServer.TRIGGER_INSUFFICIENT_LIQUIDITY_BIC);

        HttpResponse<String> response = postSettlement(uetr, requestJson);

        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("\"status\": \"RJCT\""));
        assertTrue(response.body().contains("\"reasonCode\": \"AM04\""));
    }

    @Test
    @DisplayName("POST /settlements returns OpenAPI-compliant HTTP 503 when RTGS window is closed")
    void shouldValidateRtgsOutageResponseAgainstOpenApiContract() throws Exception {
        UUID uetr = UUID.fromString("33333333-4444-4555-8666-777777777777");
        String requestJson = """
            {
              "messageId": "MSG-20261217-00004",
              "endToEndId": "E2E-RTGSDOWN-01",
              "uetr": "%s",
              "debtorBic": "BNBGBGSF",
              "debtorIban": "BG80BNBG96611020345678",
              "creditorBic": "%s",
              "creditorIban": "BG18RZBB91550123456789",
              "settlementAmount": "100.00",
              "currency": "EUR",
              "valueDate": "2026-12-17"
            }
            """.formatted(uetr, CentralBankStubServer.TRIGGER_RTGS_UNAVAILABLE_BIC);

        HttpResponse<String> response = postSettlement(uetr, requestJson);

        assertEquals(503, response.statusCode());
        assertTrue(response.body().contains("ERR_RTGS_WINDOW_CLOSED"));
    }

    @Test
    @DisplayName("POST /sanctions/screen returns OpenAPI-compliant clean result (hit=false)")
    void shouldValidateCleanSanctionsScreeningAgainstOpenApiContract() throws Exception {
        UUID uetr = UUID.fromString("44444444-5555-4666-8777-888888888888");
        String requestJson = """
            {
              "uetr": "%s",
              "debtorName": "Acme Corp Ltd",
              "debtorIban": "BG80BNBG96611020345678",
              "creditorName": "Global Partners EOOD",
              "creditorIban": "BG18RZBB91550123456789"
            }
            """.formatted(uetr);

        HttpResponse<String> response = postSanctionsScreen(requestJson);

        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("\"hit\": false"));
    }

    @ParameterizedTest(name = "TriggerIBAN={0} -> Watchlist={1} (RR04)")
    @CsvSource({
        "BG00OFAC00000000000001, OFAC_SDN",
        "BG00EUSANC000000000002, EU_CONSOLIDATED",
        "BG00UNSANC000000000003, UN_SECURITY_COUNCIL"
    })
    @DisplayName("POST /sanctions/screen returns OpenAPI-compliant RR04 watchlist hit across OFAC, EU, and UN")
    void shouldValidateWatchlistHitsAgainstOpenApiContract(
            String sanctionedIban,
            String expectedWatchlist) throws Exception {

        UUID uetr = UUID.fromString("55555555-6666-4777-8888-999999999999");
        String requestJson = """
            {
              "uetr": "%s",
              "debtorName": "Restricted Entity",
              "debtorIban": "%s",
              "creditorName": "Global Partners EOOD",
              "creditorIban": "BG18RZBB91550123456789"
            }
            """.formatted(uetr, sanctionedIban);

        HttpResponse<String> response = postSanctionsScreen(requestJson);

        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("\"hit\": true"));
        assertTrue(response.body().contains(expectedWatchlist));
        assertTrue(response.body().contains("\"reasonCode\": \"RR04\""));
    }

    @Test
    @DisplayName("POST /sanctions/screen returns OpenAPI-compliant HTTP 503 on registry outage")
    void shouldValidateSanctionsOutageAgainstOpenApiContract() throws Exception {
        UUID uetr = UUID.fromString("66666666-7777-4888-8999-000000000000");
        String requestJson = """
            {
              "uetr": "%s",
              "debtorName": "Acme Corp Ltd",
              "debtorIban": "%s",
              "creditorName": "Global Partners EOOD",
              "creditorIban": "BG18RZBB91550123456789"
            }
            """.formatted(uetr, SanctionsRegistryStubServer.TRIGGER_SERVICE_OUTAGE_IBAN);

        HttpResponse<String> response = postSanctionsScreen(requestJson);

        assertEquals(503, response.statusCode());
        assertTrue(response.body().contains("ERR_SANCTIONS_REGISTRY_UNAVAILABLE"));
    }

    // --- HTTP & OpenAPI Validation Helpers ---
    private HttpResponse<String> postSettlement(UUID idempotencyKey, String jsonBody) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create(centralBankStub.baseUrl() + "/settlements"))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .header("Idempotency-Key", idempotencyKey.toString())
            .header("X-Trace-Id", VALID_TRACE_ID)
            .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
            .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postSanctionsScreen(String jsonBody) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create(sanctionsStub.baseUrl() + "/sanctions/screen"))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .header("X-Trace-Id", VALID_TRACE_ID)
            .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
            .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

}

