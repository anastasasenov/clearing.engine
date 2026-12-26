package com.clearing.core.iso20022;

import com.clearing.core.domain.IsoReasonCode;
import com.clearing.core.domain.PaymentInstruction;
import com.clearing.core.iso20022.Iso20022Pacs008Parser.ParseResult;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URL;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exhaustive unit and security test suite for {@link Iso20022Pacs008Parser}.
 *
 * <p>Covers every validation branch, XSD schema violation, XXE attack vector,
 * missing mandatory ISO 20022 field, and optional account/party structure to achieve
 * high line/branch coverage and kill PITest mutators.</p>
 */
class Iso20022Pacs008ParserTest {

    private static Iso20022Pacs008Parser parser;

    @BeforeAll
    static void setUp() {
        URL xsdUrl = Iso20022Pacs008ParserTest.class.getResource("/xsd/pacs.008.001.08.xsd");
        assertNotNull(xsdUrl, "pacs.008.001.08.xsd must exist on classpath");
        parser = new Iso20022Pacs008Parser(xsdUrl);
    }

    @Test
    @DisplayName("Parses complete valid pacs.008.001.08 XML into immutable PaymentInstruction")
    void shouldParseCompleteValidPacs008Xml() {
        String validXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <Document xmlns="urn:iso:std:iso:20022:tech:xsd:pacs.008.001.08">
                <FIToFICstmrCdtTrf>
                    <GrpHdr>
                        <MsgId>MSG-20261217-00001</MsgId>
                        <CreDtTm>2026-12-17T09:00:00Z</CreDtTm>
                        <NbOfTxs>1</NbOfTxs>
                        <SttlmInf>
                            <SttlmMtd>CLRG</SttlmMtd>
                        </SttlmInf>
                    </GrpHdr>
                    <CdtTrfTxInf>
                        <PmtId>
                            <EndToEndId>E2E-9988776655</EndToEndId>
                            <UETR>97ed4827-7b6f-4491-a06f-b548d5a7512d</UETR>
                        </PmtId>
                        <IntrBkSttlmAmt Ccy="EUR">10000.00</IntrBkSttlmAmt>
                        <IntrBkSttlmDt>2026-12-17</IntrBkSttlmDt>
                        <ChrgBr>SLEV</ChrgBr>
                        <Dbtr>
                            <Nm>Acme Corp Ltd</Nm>
                        </Dbtr>
                        <DbtrAcct>
                            <Id>
                                <IBAN>BG80BNBG96611020345678</IBAN>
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
                                <IBAN>BG18RZBB91550123456789</IBAN>
                            </Id>
                        </CdtrAcct>
                    </CdtTrfTxInf>
                </FIToFICstmrCdtTrf>
            </Document>
            """;

        ParseResult result = parser.parseAndValidate(validXml);

        assertInstanceOf(ParseResult.Valid.class, result);
        PaymentInstruction instruction = ((ParseResult.Valid) result).instruction();
        assertEquals("MSG-20261217-00001", instruction.messageId());
        assertEquals("E2E-9988776655", instruction.endToEndId());
        assertEquals(UUID.fromString("97ed4827-7b6f-4491-a06f-b548d5a7512d"), instruction.uetr());
        assertEquals("Acme Corp Ltd", instruction.debtorName());
        assertEquals("BNBGBGSF", instruction.debtorBic());
        assertEquals("BG80BNBG96611020345678", instruction.debtorIban());
        assertEquals("Global Partners EOOD", instruction.creditorName());
        assertEquals("UNCRBGSF", instruction.creditorBic());
        assertEquals("BG18RZBB91550123456789", instruction.creditorIban());
        assertEquals(new BigDecimal("10000.00"), instruction.amount());
        assertEquals("EUR", instruction.currency());
        assertEquals(LocalDate.of(2026, 12, 17), instruction.valueDate());
        assertEquals(Instant.parse("2026-12-17T09:00:00Z"), instruction.requestedExecutionTime());
    }

    @Test
    @DisplayName("Handles optional debtor/creditor party names and <Othr> non-IBAN accounts safely")
    void shouldHandleOptionalPartiesAndNonIbanAccounts() {
        String minimalOptionalXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <Document xmlns="urn:iso:std:iso:20022:tech:xsd:pacs.008.001.08">
                <FIToFICstmrCdtTrf>
                    <GrpHdr>
                        <MsgId>MSG-OPT-001</MsgId>
                        <CreDtTm>2026-12-17T11:00:00+02:00</CreDtTm>
                        <NbOfTxs>1</NbOfTxs>
                        <SttlmInf><SttlmMtd>CLRG</SttlmMtd></SttlmInf>
                    </GrpHdr>
                    <CdtTrfTxInf>
                        <PmtId>
                            <EndToEndId>E2E-OPT-001</EndToEndId>
                            <UETR>97ed4827-7b6f-4491-a06f-b548d5a7512d</UETR>
                        </PmtId>
                        <IntrBkSttlmAmt Ccy="BGN">250.50</IntrBkSttlmAmt>
                        <IntrBkSttlmDt>2026-12-17</IntrBkSttlmDt>
                        <ChrgBr>SHAR</ChrgBr>
                        <DbtrAcct>
                            <Id><Othr><Id>INTERNAL-ACC-01</Id></Othr></Id>
                        </DbtrAcct>
                        <DbtrAgt><FinInstnId><BICFI>BNBGBGSF</BICFI></FinInstnId></DbtrAgt>
                        <CdtrAgt><FinInstnId><BICFI>UNCRBGSF</BICFI></FinInstnId></CdtrAgt>
                    </CdtTrfTxInf>
                </FIToFICstmrCdtTrf>
            </Document>
            """;

        ParseResult result = parser.parseAndValidate(minimalOptionalXml);

        assertInstanceOf(ParseResult.Valid.class, result);
        PaymentInstruction instruction = ((ParseResult.Valid) result).instruction();
        assertNull(instruction.debtorName());
        assertNull(instruction.creditorName());
        assertNull(instruction.debtorIban());
        assertNull(instruction.creditorIban());
        assertEquals(Instant.parse("2026-12-17T09:00:00Z"), instruction.requestedExecutionTime());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "\n\t  "})
    @DisplayName("Rejects null or blank XML payloads with FF01")
    void shouldRejectNullOrBlankXml(String payload) {
        ParseResult result = parser.parseAndValidate(payload);

        assertInvalidWithMessage(result, "XML payload must not be null or blank");
    }

    @Test
    @DisplayName("Rejects XSD schema violations (e.g., invalid ISO 4217 currency code) with FF01")
    void shouldRejectXsdSchemaViolation() {
        String invalidCurrencyXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <Document xmlns="urn:iso:std:iso:20022:tech:xsd:pacs.008.001.08">
                <FIToFICstmrCdtTrf>
                    <GrpHdr>
                        <MsgId>MSG-ERR-01</MsgId>
                        <CreDtTm>2026-12-17T09:00:00Z</CreDtTm>
                        <NbOfTxs>1</NbOfTxs>
                        <SttlmInf><SttlmMtd>CLRG</SttlmMtd></SttlmInf>
                    </GrpHdr>
                    <CdtTrfTxInf>
                        <PmtId>
                            <EndToEndId>E2E-1</EndToEndId>
                            <UETR>97ed4827-7b6f-4491-a06f-b548d5a7512d</UETR>
                        </PmtId>
                        <IntrBkSttlmAmt Ccy="EURO">100.00</IntrBkSttlmAmt>
                        <IntrBkSttlmDt>2026-12-17</IntrBkSttlmDt>
                        <ChrgBr>SLEV</ChrgBr>
                        <DbtrAgt><FinInstnId><BICFI>BNBGBGSF</BICFI></FinInstnId></DbtrAgt>
                        <CdtrAgt><FinInstnId><BICFI>UNCRBGSF</BICFI></FinInstnId></CdtrAgt>
                    </CdtTrfTxInf>
                </FIToFICstmrCdtTrf>
            </Document>
            """;

        ParseResult result = parser.parseAndValidate(invalidCurrencyXml);

        assertInvalidWithMessage(result, "ISO 20022 pacs.008 XSD validation failed");
    }

    @Test
    @DisplayName("Blocks XML External Entity (XXE) injection attempts with FF01")
    void shouldBlockXxeAttack() {
        String xxePayload = """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE foo [ <!ENTITY xxe SYSTEM "file:///etc/passwd"> ]>
            <Document xmlns="urn:iso:std:iso:20022:tech:xsd:pacs.008.001.08">
                <FIToFICstmrCdtTrf>
                    <GrpHdr><MsgId>&xxe;</MsgId></GrpHdr>
                </FIToFICstmrCdtTrf>
            </Document>
            """;

        ParseResult result = parser.parseAndValidate(xxePayload);

        assertInvalidWithMessage(result, "ISO 20022 pacs.008 XSD validation failed");
    }

    @Test
    @DisplayName("Rejects batch messages or mismatches between NbOfTxs and transaction count")
    void shouldRejectNonSingleTransactionOrMismatchedNbOfTxs() {
        String mismatchedNbOfTxsXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <Document xmlns="urn:iso:std:iso:20022:tech:xsd:pacs.008.001.08">
                <FIToFICstmrCdtTrf>
                    <GrpHdr>
                        <MsgId>MSG-BATCH-01</MsgId>
                        <CreDtTm>2026-12-17T09:00:00Z</CreDtTm>
                        <NbOfTxs>2</NbOfTxs>
                        <SttlmInf><SttlmMtd>CLRG</SttlmMtd></SttlmInf>
                    </GrpHdr>
                    <CdtTrfTxInf>
                        <PmtId>
                            <EndToEndId>E2E-1</EndToEndId>
                            <UETR>97ed4827-7b6f-4491-a06f-b548d5a7512d</UETR>
                        </PmtId>
                        <IntrBkSttlmAmt Ccy="EUR">100.00</IntrBkSttlmAmt>
                        <IntrBkSttlmDt>2026-12-17</IntrBkSttlmDt>
                        <ChrgBr>SLEV</ChrgBr>
                        <DbtrAgt><FinInstnId><BICFI>BNBGBGSF</BICFI></FinInstnId></DbtrAgt>
                        <CdtrAgt><FinInstnId><BICFI>UNCRBGSF</BICFI></FinInstnId></CdtrAgt>
                    </CdtTrfTxInf>
                </FIToFICstmrCdtTrf>
            </Document>
            """;

        String secondTx = """
                    <CdtTrfTxInf>
                        <PmtId>
                            <EndToEndId>E2E-2</EndToEndId>
                            <UETR>97ed4827-7b6f-4491-a06f-b548d5a7512e</UETR>
                        </PmtId>
                        <IntrBkSttlmAmt Ccy="EUR">200.00</IntrBkSttlmAmt>
                        <IntrBkSttlmDt>2026-12-17</IntrBkSttlmDt>
                        <ChrgBr>SLEV</ChrgBr>
                        <DbtrAgt><FinInstnId><BICFI>BNBGBGSF</BICFI></FinInstnId></DbtrAgt>
                        <CdtrAgt><FinInstnId><BICFI>UNCRBGSF</BICFI></FinInstnId></CdtrAgt>
                    </CdtTrfTxInf>
            """;

        String twoTransactionsXml = mismatchedNbOfTxsXml
                .replace("<NbOfTxs>2</NbOfTxs>", "<NbOfTxs>1</NbOfTxs>")
                .replace("</CdtTrfTxInf>", "</CdtTrfTxInf>\n" + secondTx);

        assertInvalidWithMessage(
                parser.parseAndValidate(mismatchedNbOfTxsXml),
                "Expected single-transaction pacs.008 message"
        );
        assertInvalidWithMessage(
                parser.parseAndValidate(twoTransactionsXml),
                "Expected single-transaction pacs.008 message"
        );
    }

    @Test
    @DisplayName("Rejects CreDtTm timestamps lacking an explicit UTC or numeric timezone offset")
    void shouldRejectTimestampWithoutExplicitTimezone() {
        String floatingTimestampXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <Document xmlns="urn:iso:std:iso:20022:tech:xsd:pacs.008.001.08">
                <FIToFICstmrCdtTrf>
                    <GrpHdr>
                        <MsgId>MSG-TZ-01</MsgId>
                        <CreDtTm>2026-12-17T09:00:00</CreDtTm>
                        <NbOfTxs>1</NbOfTxs>
                        <SttlmInf><SttlmMtd>CLRG</SttlmMtd></SttlmInf>
                    </GrpHdr>
                    <CdtTrfTxInf>
                        <PmtId>
                            <EndToEndId>E2E-1</EndToEndId>
                            <UETR>97ed4827-7b6f-4491-a06f-b548d5a7512d</UETR>
                        </PmtId>
                        <IntrBkSttlmAmt Ccy="EUR">100.00</IntrBkSttlmAmt>
                        <IntrBkSttlmDt>2026-12-17</IntrBkSttlmDt>
                        <ChrgBr>SLEV</ChrgBr>
                        <DbtrAgt><FinInstnId><BICFI>BNBGBGSF</BICFI></FinInstnId></DbtrAgt>
                        <CdtrAgt><FinInstnId><BICFI>UNCRBGSF</BICFI></FinInstnId></CdtrAgt>
                    </CdtTrfTxInf>
                </FIToFICstmrCdtTrf>
            </Document>
            """;

        assertInvalidWithMessage(
                parser.parseAndValidate(floatingTimestampXml),
                "CreDtTm must specify an explicit UTC or numeric timezone offset"
        );
    }

    @Test
    @DisplayName("Rejects messages missing mandatory UETR, IntrBkSttlmDt, or Agent BICFI")
    void shouldRejectMissingMandatoryBusinessIdentifiers() {
        String baseValidXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <Document xmlns="urn:iso:std:iso:20022:tech:xsd:pacs.008.001.08">
                <FIToFICstmrCdtTrf>
                    <GrpHdr>
                        <MsgId>MSG-MAND-01</MsgId>
                        <CreDtTm>2026-12-17T09:00:00Z</CreDtTm>
                        <NbOfTxs>1</NbOfTxs>
                        <SttlmInf><SttlmMtd>CLRG</SttlmMtd></SttlmInf>
                    </GrpHdr>
                    <CdtTrfTxInf>
                        <PmtId>
                            <EndToEndId>E2E-1</EndToEndId>
                            <UETR>97ed4827-7b6f-4491-a06f-b548d5a7512d</UETR>
                        </PmtId>
                        <IntrBkSttlmAmt Ccy="EUR">100.00</IntrBkSttlmAmt>
                        <IntrBkSttlmDt>2026-12-17</IntrBkSttlmDt>
                        <ChrgBr>SLEV</ChrgBr>
                        <DbtrAgt><FinInstnId><BICFI>BNBGBGSF</BICFI></FinInstnId></DbtrAgt>
                        <CdtrAgt><FinInstnId><BICFI>UNCRBGSF</BICFI></FinInstnId></CdtrAgt>
                    </CdtTrfTxInf>
                </FIToFICstmrCdtTrf>
            </Document>
            """;

        // 1. Missing UETR
        String missingUetrXml = baseValidXml.replace(
                "<UETR>97ed4827-7b6f-4491-a06f-b548d5a7512d</UETR>", ""
        );
        assertInvalidWithMessage(
                parser.parseAndValidate(missingUetrXml),
                "Mandatory ISO 20022 UETR element is missing"
        );

        // 2. Missing IntrBkSttlmDt
        String missingValueDateXml = baseValidXml.replace(
                "<IntrBkSttlmDt>2026-12-17</IntrBkSttlmDt>", ""
        );
        assertInvalidWithMessage(
                parser.parseAndValidate(missingValueDateXml),
                "Mandatory IntrBkSttlmDt (interbank settlement value date) is missing"
        );

        // 3. Missing Debtor BICFI
        String missingDebtorBicXml = baseValidXml.replace(
                "<DbtrAgt><FinInstnId><BICFI>BNBGBGSF</BICFI></FinInstnId></DbtrAgt>",
                "<DbtrAgt><FinInstnId></FinInstnId></DbtrAgt>"
        );
        assertInvalidWithMessage(
                parser.parseAndValidate(missingDebtorBicXml),
                "Both DbtrAgt and CdtrAgt must specify a valid BICFI identifier"
        );

        // 4. Missing Creditor BICFI
        String missingCreditorBicXml = baseValidXml.replace(
                "<CdtrAgt><FinInstnId><BICFI>UNCRBGSF</BICFI></FinInstnId></CdtrAgt>",
                "<CdtrAgt><FinInstnId></FinInstnId></CdtrAgt>"
        );
        assertInvalidWithMessage(
                parser.parseAndValidate(missingCreditorBicXml),
                "Both DbtrAgt and CdtrAgt must specify a valid BICFI identifier"
        );
    }

    @Test
    @DisplayName("Constructor fails fast when XSD resource URL is null or unreachable")
    void shouldFailFastOnInvalidConstructorResourceUrl() throws Exception {
        assertThrows(NullPointerException.class, () -> new Iso20022Pacs008Parser(null));
        URL unreachableUrl = URI.create("file:///non-existent-path/missing-pacs008.xsd").toURL();
        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> new Iso20022Pacs008Parser(unreachableUrl)
        );
        assertTrue(ex.getMessage().contains("Failed to initialize ISO 20022 pacs.008"));
    }

    private void assertInvalidWithMessage(ParseResult result, String expectedFragment) {
        assertInstanceOf(ParseResult.Invalid.class, result);
        var invalid = (ParseResult.Invalid) result;
        assertEquals(IsoReasonCode.FF01, invalid.reasonCode());
        assertTrue(
                invalid.errorMessage().contains(expectedFragment),
                () -> "Expected error message to contain '" + expectedFragment + "', got: " + invalid.errorMessage()
        );
    }
}

