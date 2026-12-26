package com.clearing.simulator;

import com.github.tomakehurst.wiremock.WireMockServer;

import java.util.Objects;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;

/**
 * Programmable WireMock simulator emulating the external AML / Sanctions Screening Gateway
 * ({@code POST /api/v1/sanctions/screen}).
 *
 * <p>Conforms strictly to {@code contracts/openapi-centralbank-gateway.yaml}:
 * <ul>
 *   <li>Requires a valid 32-hex-character W3C {@code X-Trace-Id} correlation header.</li>
 *   <li>Dynamically echoes the request {@code uetr} into the JSON response via WireMock
 *       response templating.</li>
 *   <li>Provides deterministic watchlist trigger IBANs and party names for testing
 *       {@code OFAC_SDN}, {@code EU_CONSOLIDATED}, and {@code UN_SECURITY_COUNCIL} hits
 *       ({@code RR04}), gateway outages ({@code HTTP 503} fail-closed), and clean passes.</li>
 * </ul>
 */
public final class SanctionsRegistryStubServer implements AutoCloseable {

    public static final String SANCTIONS_SCREEN_PATH = "/api/v1/sanctions/screen";

    /**
     * Deterministic trigger IBANs matching simulated regulatory watchlists.
     */
    public static final String TRIGGER_OFAC_SANCTIONED_IBAN = "BG00OFAC00000000000001";
    public static final String TRIGGER_EU_SANCTIONED_IBAN = "BG00EUSANC000000000002";
    public static final String TRIGGER_UN_SANCTIONED_IBAN = "BG00UNSANC000000000003";
    public static final String TRIGGER_SERVICE_OUTAGE_IBAN = "BG00SANCERR00000000004";

    private static final String TRACE_ID_REGEX = "^[0-9a-f]{32}$";

    private final WireMockServer wireMockServer;
    private final boolean ownsServerLifecycle;

    /**
     * Creates a standalone Sanctions Registry stub server bound to an ephemeral free TCP port.
     */
    public SanctionsRegistryStubServer() {
        this(0);
    }

    /**
     * Creates a standalone Sanctions Registry stub server bound to the specified TCP port
     * ({@code 0} selects a dynamic ephemeral port).
     *
     * @param port TCP port to bind
     */
    public SanctionsRegistryStubServer(int port) {
        this.wireMockServer = new WireMockServer(
            wireMockConfig()
                .port(port)
                .templatingEnabled(true)
        );
        this.ownsServerLifecycle = true;
    }

    /**
     * Attaches sanctions screening stubs onto an existing shared {@link WireMockServer}
     * (useful when running Central Bank and Sanctions gateways under a single base URL).
     *
     * @param sharedWireMockServer running or unstarted shared WireMockServer instance
     */
    public SanctionsRegistryStubServer(WireMockServer sharedWireMockServer) {
        this.wireMockServer = Objects.requireNonNull(
            sharedWireMockServer,
            "sharedWireMockServer must not be null"
        );
        this.ownsServerLifecycle = false;
    }

    /**
     * Starts the underlying WireMock HTTP server (if owned) and registers all default stubs.
     */
    public void start() {
        if (ownsServerLifecycle && !wireMockServer.isRunning()) {
            wireMockServer.start();
        }
        registerDefaultSanctionsStubs();
    }

    /**
     * Resets request logs and re-applies default sanctions screening stubs.
     */
    public void reset() {
        if (ownsServerLifecycle) {
            wireMockServer.resetAll();
        }
        registerDefaultSanctionsStubs();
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
     * Registers deterministic OpenAPI 3.1.0 compliant stubs ordered from specific watchlist
     * trigger rules (priority 1-4) to the default clean pass handler (priority 10).
     */
    public void registerDefaultSanctionsStubs() {
        // Priority 1: OFAC SDN Watchlist Match -> hit=true, reasonCode=RR04
        registerWatchlistHitStub(1, TRIGGER_OFAC_SANCTIONED_IBAN, "OFAC_SDN");

        // Priority 2: EU Consolidated Sanctions Watchlist Match -> hit=true, reasonCode=RR04
        registerWatchlistHitStub(2, TRIGGER_EU_SANCTIONED_IBAN, "EU_CONSOLIDATED");

        // Priority 3: UN Security Council Sanctions Watchlist Match -> hit=true, reasonCode=RR04
        registerWatchlistHitStub(3, TRIGGER_UN_SANCTIONED_IBAN, "UN_SECURITY_COUNCIL");

        // Priority 4: Simulate Sanctions Registry Outage -> HTTP 503 (enforces fail-closed policy)
        wireMockServer.stubFor(post(urlEqualTo(SANCTIONS_SCREEN_PATH))
            .atPriority(4)
            .withHeader("X-Trace-Id", matching(TRACE_ID_REGEX))
            .withRequestBody(matchingJsonPath(
                "$[?(@.debtorIban == '" + TRIGGER_SERVICE_OUTAGE_IBAN + "' || @.creditorIban == '" + TRIGGER_SERVICE_OUTAGE_IBAN + "')]"
            ))
            .willReturn(aResponse()
                .withStatus(503)
                .withHeader("Content-Type", "application/json")
                .withBody("""
                    {
                      "errorCode": "ERR_SANCTIONS_REGISTRY_UNAVAILABLE",
                      "message": "External OFAC/EU sanctions screening service is temporarily unavailable",
                      "timestamp": "2026-12-17T09:00:00.450Z"
                    }
                    """)));

        // Priority 10: Default clean screening result -> hit=false, reasonCode=null
        wireMockServer.stubFor(post(urlEqualTo(SANCTIONS_SCREEN_PATH))
            .atPriority(10)
            .withHeader("X-Trace-Id", matching(TRACE_ID_REGEX))
            .willReturn(aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withTransformers("response-template")
                .withBody("""
                    {
                      "uetr": "{{jsonPath request.body '$.uetr'}}",
                      "hit": false,
                      "matchedLists": [],
                      "reasonCode": null,
                      "screenedAt": "2026-12-17T09:00:00.450Z"
                    }
                    """)));
    }

    private void registerWatchlistHitStub(int priority, String triggerIban, String watchlistName) {
        wireMockServer.stubFor(post(urlEqualTo(SANCTIONS_SCREEN_PATH))
            .atPriority(priority)
            .withHeader("X-Trace-Id", matching(TRACE_ID_REGEX))
            .withRequestBody(matchingJsonPath(
                "$[?(@.debtorIban == '" + triggerIban + "' || @.creditorIban == '" + triggerIban + "')]"
            ))
            .willReturn(aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withTransformers("response-template")
                .withBody("""
                    {
                      "uetr": "{{jsonPath request.body '$.uetr'}}",
                      "hit": true,
                      "matchedLists": ["%s"],
                      "reasonCode": "RR04",
                      "screenedAt": "2026-12-17T09:00:00.450Z"
                    }
                    """.formatted(watchlistName))));
    }

    @Override
    public void close() {
        if (ownsServerLifecycle && wireMockServer.isRunning()) {
            wireMockServer.stop();
        }
    }
}

