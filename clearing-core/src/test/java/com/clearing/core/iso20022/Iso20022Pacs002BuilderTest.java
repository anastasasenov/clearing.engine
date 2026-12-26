package com.clearing.core.iso20022;

import com.clearing.core.domain.ClearingDecision;
import com.clearing.core.domain.IsoReasonCode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URL;
import java.time.Instant;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exhaustive unit and schema-compliance test suite for {@link Iso20022Pacs002Builder}.
 *
 * <p>Verifies outbound ISO 20022 {@code pacs.002.001.10} XML generation across all
 * {@link ClearingDecision} variants, ISO 20022 rejection reason codes, boundary lengths
 * for {@code statusMessageId} (35 chars) and {@code AddtlInf} (105 chars), and fail-fast
 * constructor/argument validation.</p>
 */
class Iso20022Pacs002BuilderTest {

    private static final Instant DECIDED_AT = Instant.parse("2026-12-17T09:00:01Z");
    private static final Instant REPORT_CREATED_AT = Instant.parse("2026-12-17T09:00:02Z");
    private static final UUID SAMPLE_UETR = UUID.fromString("97ed4827-7b6f-4491-a06f-b548d5a7512d");
    private static final String ORIG_MSG_ID = "MSG-20261217-00001";

    private static Iso20022Pacs002Builder builder;

    @BeforeAll
    static void setUp() {
        URL xsdUrl = Iso20022Pacs002BuilderTest.class.getResource("/xsd/pacs.002.001.10.xsd");
        assertNotNull(xsdUrl, "pacs.002.001.10.xsd must exist on classpath");
        builder = new Iso20022Pacs002Builder(xsdUrl);
    }

    @Test
    @DisplayName("Builds XSD-valid pacs.002.001.10 XML with ACCP status for Approved clearing decision")
    void shouldBuildValidAccpStatusReportForApprovedDecision() {
        ClearingDecision.Approved approved = new ClearingDecision.Approved(
            ORIG_MSG_ID,
            SAMPLE_UETR,
            new BigDecimal("10000.00"),
            new BigDecimal("10.00"),
            new BigDecimal("10010.00"),
            "EUR",
            DECIDED_AT
        );

        // Exact 35-character boundary statusMessageId (Max35Text)
        String maxLenStatusMsgId = "STS-" + "0".repeat(31);
        assertEquals(35, maxLenStatusMsgId.length());

        String xml = builder.buildStatusReport(approved, maxLenStatusMsgId, REPORT_CREATED_AT);
        String compactXml = compactXml(xml);

        assertTrue(
            xml.contains("urn:iso:std:iso:20022:tech:xsd:pacs.002.001.10"),
            () -> "Expected pacs.002.001.10 namespace in generated XML:\n" + xml
        );
        assertElementEquals(compactXml, xml, "MsgId", maxLenStatusMsgId);
        assertElementEquals(compactXml, xml, "OrgnlMsgId", ORIG_MSG_ID);
        assertElementEquals(compactXml, xml, "OrgnlMsgNmId", "pacs.008.001.08");
        assertElementEquals(compactXml, xml, "OrgnlUETR", SAMPLE_UETR.toString());
        assertElementEquals(compactXml, xml, "TxSts", "ACCP");
        assertElementEquals(compactXml, xml, "AccptncDtTm", "2026-12-17T09:00:01.000Z");
        assertFalse(
            hasElement(compactXml, "StsRsnInf"),
            () -> "Did not expect StsRsnInf in ACCP status report:\n" + xml
        );
    }

    @ParameterizedTest(name = "Rejection ReasonCode={0} produces valid RJCT pacs.002 XML")
    @EnumSource(IsoReasonCode.class)
    @DisplayName("Builds XSD-valid pacs.002.001.10 XML with RJCT status for all ISO reason codes")
    void shouldBuildValidRjctStatusReportForAllReasonCodes(IsoReasonCode reasonCode) {
        ClearingDecision.Rejected rejected = new ClearingDecision.Rejected(
            ORIG_MSG_ID,
            SAMPLE_UETR,
            reasonCode,
            reasonCode.standardDescription(),
            DECIDED_AT
        );

        String xml = builder.buildStatusReport(rejected, "STS-20261217-00001", REPORT_CREATED_AT);
        String compactXml = compactXml(xml);
        String escapedDescription = escapeXmlText(reasonCode.standardDescription());

        assertElementEquals(compactXml, xml, "TxSts", "RJCT");
        assertElementEquals(compactXml, xml, "Cd", reasonCode.name());
        assertElementEquals(compactXml, xml, "AddtlInf", escapedDescription);
        assertFalse(
            hasElement(compactXml, "AccptncDtTm"),
            () -> "Did not expect AccptncDtTm in RJCT status report:\n" + xml
        );
    }

    @Test
    @DisplayName("Truncates diagnostic descriptions exceeding 105 characters to satisfy Max105Text XSD facet")
    void shouldTruncateAdditionalInfoAtExact105CharacterBoundary() {
        String exact105Chars = "A".repeat(105);
        String overLimit150Chars = "B".repeat(150);

        ClearingDecision.Rejected exactDecision = new ClearingDecision.Rejected(
            ORIG_MSG_ID, SAMPLE_UETR, IsoReasonCode.FF01, exact105Chars, DECIDED_AT
        );
        ClearingDecision.Rejected overLimitDecision = new ClearingDecision.Rejected(
            ORIG_MSG_ID, SAMPLE_UETR, IsoReasonCode.FF01, overLimit150Chars, DECIDED_AT
        );

        String exactRawXml = builder.buildStatusReport(exactDecision, "STS-105-EXACT", REPORT_CREATED_AT);
        String truncatedRawXml = builder.buildStatusReport(overLimitDecision, "STS-105-TRUNC", REPORT_CREATED_AT);
        String exactXml = compactXml(exactRawXml);
        String truncatedXml = compactXml(truncatedRawXml);

        assertElementEquals(exactXml, exactRawXml, "AddtlInf", exact105Chars);
        assertElementEquals(truncatedXml, truncatedRawXml, "AddtlInf", "B".repeat(105));
        assertFalse(truncatedXml.contains("B".repeat(106)));
    }

    @ParameterizedTest(name = "Invalid statusMessageId={0}")
    @NullAndEmptySource
    @ValueSource(strings = {
        "   ",
        "STS-20261217-00000000000000000000001" // 36 characters (exceeds Max35Text)
    })
    @DisplayName("Rejects null, blank, or >35-char statusMessageId values")
    void shouldRejectInvalidStatusMessageId(String invalidStatusMsgId) {
        ClearingDecision.Approved approved = new ClearingDecision.Approved(
            ORIG_MSG_ID,
            SAMPLE_UETR,
            new BigDecimal("100.00"),
            new BigDecimal("0.50"),
            new BigDecimal("100.50"),
            "EUR",
            DECIDED_AT
        );

        assertThrows(
            RuntimeException.class,
            () -> builder.buildStatusReport(approved, invalidStatusMsgId, REPORT_CREATED_AT)
        );
    }

    @Test
    @DisplayName("Validates null arguments and unreachable constructor XSD URLs")
    void shouldFailFastOnNullArgumentsAndInvalidConstructorUrl() throws Exception {
        ClearingDecision.Approved approved = new ClearingDecision.Approved(
            ORIG_MSG_ID,
            SAMPLE_UETR,
            new BigDecimal("100.00"),
            new BigDecimal("0.50"),
            new BigDecimal("100.50"),
            "EUR",
            DECIDED_AT
        );

        assertThrows(
            NullPointerException.class,
            () -> builder.buildStatusReport(null, "STS-001", REPORT_CREATED_AT)
        );
        assertThrows(
            NullPointerException.class,
            () -> builder.buildStatusReport(approved, "STS-001", null)
        );
        assertThrows(
            NullPointerException.class,
            () -> new Iso20022Pacs002Builder(null)
        );

        URL unreachableUrl = URI.create("file:///non-existent-path/missing-pacs002.xsd").toURL();
        IllegalStateException ex = assertThrows(
            IllegalStateException.class,
            () -> new Iso20022Pacs002Builder(unreachableUrl)
        );
        assertTrue(ex.getMessage().contains("Failed to initialize ISO 20022 pacs.002"));
    }

    private static String compactXml(String xml) {
        return xml.replaceAll(">\\s+<", "><");
    }

    private static void assertElementEquals(
        String compactXml,
        String rawXml,
        String localName,
        String expectedValue
    ) {
        Pattern pattern = Pattern.compile(
            "(?:<|(?:<[A-Za-z0-9_.-]+:))" + Pattern.quote(localName)
                + "(?:\\s[^>]*)?>" + Pattern.quote(expectedValue)
                + "</(?:[A-Za-z0-9_.-]+:)?" + Pattern.quote(localName) + ">"
        );
        assertTrue(
            pattern.matcher(compactXml).find(),
            () -> "Expected <" + localName + ">" + expectedValue + "</" + localName + "> in generated XML:\n" + rawXml
        );
    }

    private static boolean hasElement(String compactXml, String localName) {
        Pattern pattern = Pattern.compile(
            "(?:<|(?:<[A-Za-z0-9_.-]+:))" + Pattern.quote(localName) + "(?:\\s|/|>)");
        return pattern.matcher(compactXml).find();
    }

    private static String escapeXmlText(String value) {
        return value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;");
    }
}


