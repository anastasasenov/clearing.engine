package com.clearing.simulator;

import com.github.tomakehurst.wiremock.WireMockServer;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;

/**
 * Programmable WireMock simulator emulating the Central Bank RTGS / SEPA
 * Settlement Gateway ({@code POST /api/v1/settlements}).
 *
 * <p>Conforms strictly to {@code contracts/openapi-centralbank-gateway.yaml}:
 * <ul>
 *   <li>Requires valid UUID {@code Idempotency-Key} and 32-hex-char {@code X-Trace-Id} headers.</li>
 *   <li>Dynamically echoes the request {@code uetr} into the JSON response using WireMock
 *       response templating.</li>
 *   <li>Provides deterministic trigger rules for testing standardized ISO 20022 settlement
 *       outcomes: {@code ACCP} (default), {@code AC04} (closed creditor IBAN),
 *       {@code AM04} (insufficient participant liquidity), and {@code 503} (RTGS window closed).</li>
 * </ul>
 */
public final class CentralBankStubServer implements AutoCloseable {

    public static final String SETTLEMENTS_PATH = "/api/v1/settlements";
    public static final String TRIGGER_CLOSED_ACCOUNT_IBAN = "BG00CLOSED00000000000001";
    public static final String TRIGGER_INSUFFICIENT_LIQUIDITY_BIC = "LIQFAILX"; // Valid 8-char BIC
    public static final String TRIGGER_RTGS_UNAVAILABLE_BIC = "RTGSDOWNXXX";     // Valid 11-char BIC

    private static final String UUID_REGEX =
        "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$";
    private static final String TRACE_ID_REGEX = "^[0-9a-f]{32}$";

    private final WireMockServer wireMockServer;

    /**
     * Creates a Central Bank stub server bound to an ephemeral free TCP port.
     */
    public CentralBankStubServer() {
        this(0);
    }

    /**
     * Creates a Central Bank stub server bound to the specified TCP port
     * ({@code 0} selects a dynamic ephemeral port).
     *
     * @param port TCP port to bind
     */
    public CentralBankStubServer(int port) {
        this.wireMockServer = new WireMockServer(
            wireMockConfig()
                .port(port)
                .templatingEnabled(true)
        );
    }

    /**
     * Starts the underlying WireMock HTTP server and registers all default OpenAPI stubs.
     */
    public void start() {
        wireMockServer.start();
        registerDefaultSettlementStubs();
    }

    /**
     * Resets request logs and re-applies default Central Bank settlement stubs.
     */
    public void reset() {
        wireMockServer.resetAll();
        registerDefaultSettlementStubs();
    }

    /**
     * Returns the base API URL (e.g., {@code http://localhost:8089/api/v1}).
     *
     * @return base URL including {@code /api/v1} prefix
     */
    public String baseUrl() {
        return "http://localhost:" + wireMockServer.port() + "/api/v1";
    }

    /**
     * Returns the bound TCP port.
     *
     * @return listening HTTP port
     */
    public int port() {
        return wireMockServer.port();
    }

    /**
     * Exposes the underlying {@link WireMockServer} for custom per-test stubbing or verification.
     *
     * @return active WireMockServer instance
     */
    public WireMockServer server() {
        return wireMockServer;
    }

    /**
     * Registers deterministic OpenAPI 3.1.0 compliant stubs ordered from most-specific
     * trigger rules (priority 1-4) to the default happy-path {@code ACCP} handler (priority 10).
     */
    public void registerDefaultSettlementStubs() {
        // Priority 1: Simulate closed beneficiary account at receiving bank -> RJCT (AC04)
        wireMockServer.stubFor(post(urlEqualTo(SETTLEMENTS_PATH))
            .atPriority(1)
            .withHeader("Idempotency-Key", matching(UUID_REGEX))
            .withHeader("X-Trace-Id", matching(TRACE_ID_REGEX))
            .withRequestBody(matchingJsonPath("$[?(@.creditorIban == '" + TRIGGER_CLOSED_ACCOUNT_IBAN + "')]"))
            .willReturn(aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withTransformers("response-template")
                .withBody("""
                    {
                      "uetr": "{{jsonPath request.body '$.uetr'}}",
                      "status": "RJCT",
                      "reasonCode": "AC04",
                      "reasonDescription": "Creditor account number is closed at receiving institution",
                      "settledAt": "2026-12-17T09:00:01.000Z"
                    }
                    """)));

        // Priority 2: Simulate insufficient participant liquidity on TARGET2 account -> RJCT (AM04)
        wireMockServer.stubFor(post(urlEqualTo(SETTLEMENTS_PATH))
            .atPriority(2)
            .withHeader("Idempotency-Key", matching(UUID_REGEX))
            .withHeader("X-Trace-Id", matching(TRACE_ID_REGEX))
            .withRequestBody(matchingJsonPath("$[?(@.debtorBic == '" + TRIGGER_INSUFFICIENT_LIQUIDITY_BIC + "')]"))
            .willReturn(aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withTransformers("response-template")
                .withBody("""
                    {
                      "uetr": "{{jsonPath request.body '$.uetr'}}",
                      "status": "RJCT",
                      "reasonCode": "AM04",
                      "reasonDescription": "Insufficient funds on participant RTGS settlement account",
                      "settledAt": "2026-12-17T09:00:01.000Z"
                    }
                    """)));

        // Priority 3: Simulate Central Bank RTGS settlement window closed -> HTTP 503
        wireMockServer.stubFor(post(urlEqualTo(SETTLEMENTS_PATH))
            .atPriority(3)
            .withHeader("Idempotency-Key", matching(UUID_REGEX))
            .withHeader("X-Trace-Id", matching(TRACE_ID_REGEX))
            .withRequestBody(matchingJsonPath("$[?(@.creditorBic == '" + TRIGGER_RTGS_UNAVAILABLE_BIC + "')]"))
            .willReturn(aResponse()
                .withStatus(503)
                .withHeader("Content-Type", "application/json")
                .withBody("""
                    {
                      "errorCode": "ERR_RTGS_WINDOW_CLOSED",
                      "message": "TARGET2 / SEPA settlement window is currently closed for maintenance",
                      "timestamp": "2026-12-17T09:00:01.000Z"
                    }
                    """)));

        // Priority 10: Default happy-path interbank settlement confirmation -> ACCP
        wireMockServer.stubFor(post(urlEqualTo(SETTLEMENTS_PATH))
            .atPriority(10)
            .withHeader("Idempotency-Key", matching(UUID_REGEX))
            .withHeader("X-Trace-Id", matching(TRACE_ID_REGEX))
            .willReturn(aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withTransformers("response-template")
                .withBody("""
                    {
                      "uetr": "{{jsonPath request.body '$.uetr'}}",
                      "status": "ACCP",
                      "reasonCode": null,
                      "reasonDescription": null,
                      "settledAt": "2026-12-17T09:00:01.000Z"
                    }
                    """)));
    }

    @Override
    public void close() {
        if (wireMockServer.isRunning()) {
            wireMockServer.stop();
        }
    }
}

