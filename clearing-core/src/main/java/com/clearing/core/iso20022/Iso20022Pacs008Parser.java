package com.clearing.core.iso20022;

import com.clearing.core.domain.IsoReasonCode;
import com.clearing.core.domain.PaymentInstruction;
import com.clearing.core.iso20022.generated.pacs008.ActiveCurrencyAndAmount;
import com.clearing.core.iso20022.generated.pacs008.BranchAndFinancialInstitutionIdentification6;
import com.clearing.core.iso20022.generated.pacs008.CashAccount38;
import com.clearing.core.iso20022.generated.pacs008.CreditTransferTransaction39;
import com.clearing.core.iso20022.generated.pacs008.Document;
import com.clearing.core.iso20022.generated.pacs008.FIToFICustomerCreditTransferV08;
import com.clearing.core.iso20022.generated.pacs008.GroupHeader93;
import com.clearing.core.iso20022.generated.pacs008.PartyIdentification135;
import jakarta.xml.bind.JAXBContext;
import jakarta.xml.bind.JAXBElement;
import jakarta.xml.bind.JAXBException;
import jakarta.xml.bind.Unmarshaller;
import org.xml.sax.SAXException;

import javax.xml.XMLConstants;
import javax.xml.datatype.DatatypeConstants;
import javax.xml.datatype.XMLGregorianCalendar;
import javax.xml.transform.stream.StreamSource;
import javax.xml.validation.Schema;
import javax.xml.validation.SchemaFactory;
import java.io.StringReader;
import java.net.URL;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Anti-Corruption Layer (ACL) parser and W3C XSD schema validator for inbound
 * ISO 20022 {@code pacs.008.001.08} ({@code FIToFICustomerCreditTransferV08}) messages.
 *
 * <p>Security &amp; determinism guarantees:
 * <ul>
 *   <li><b>XXE Protection:</b> External DTDs and external schemas are strictly disabled on the
 *       {@link SchemaFactory} to prevent XML External Entity injection attacks.</li>
 *   <li><b>Strict XSD Validation:</b> Unmarshalling validates XML structure, element ordering,
 *       and ISO 20022 facet patterns against {@code pacs.008.001.08.xsd} prior to mapping.</li>
 *   <li><b>Explicit Timezone Enforcement:</b> Rejects timestamps lacking an explicit UTC or
 *       numeric offset to eliminate JVM default timezone non-determinism.</li>
 *   <li><b>Clean Domain Boundary:</b> Immediately converts mutable JAXB objects into an
 *       immutable {@link PaymentInstruction} record.</li>
 * </ul>
 */
public final class Iso20022Pacs008Parser {

    private final JAXBContext jaxbContext;
    private final Schema pacs008Schema;

    /**
     * Initializes a thread-safe JAXB context and pre-compiled W3C XML Schema validator.
     *
     * @param xsdResourceUrl classpath or file URL pointing to {@code pacs.008.001.08.xsd}
     * @throws NullPointerException  if {@code xsdResourceUrl} is null
     * @throws IllegalStateException if the JAXB context or XSD schema cannot be initialized
     */
    public Iso20022Pacs008Parser(URL xsdResourceUrl) {
        Objects.requireNonNull(xsdResourceUrl, "xsdResourceUrl must not be null");
        try {
            this.jaxbContext = JAXBContext.newInstance(Document.class);
            SchemaFactory schemaFactory = SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI);
            schemaFactory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            schemaFactory.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            this.pacs008Schema = schemaFactory.newSchema(xsdResourceUrl);
        } catch (JAXBException | SAXException e) {
            throw new IllegalStateException("Failed to initialize ISO 20022 pacs.008 JAXB context or XSD schema", e);
        }
    }

    /**
     * Validates a raw XML payload against {@code pacs.008.001.08.xsd} and maps it
     * into a normalized {@link PaymentInstruction}.
     *
     * @param rawXml raw UTF-8 XML string
     * @return {@link ParseResult.Valid} containing the normalized domain instruction, or
     *         {@link ParseResult.Invalid} with ISO reason code {@link IsoReasonCode#FF01}
     */
    public ParseResult parseAndValidate(String rawXml) {
        if (rawXml == null || rawXml.isBlank()) {
            return new ParseResult.Invalid(IsoReasonCode.FF01, "XML payload must not be null or blank");
        }

        try {
            Unmarshaller unmarshaller = jaxbContext.createUnmarshaller();
            unmarshaller.setSchema(pacs008Schema);

            StreamSource source = new StreamSource(new StringReader(rawXml));
            JAXBElement<Document> rootElement = unmarshaller.unmarshal(source, Document.class);

            return mapToDomain(rootElement.getValue());
        } catch (JAXBException e) {
            String details = (e.getLinkedException() != null)
                ? e.getLinkedException().getMessage()
                : e.getMessage();
            return new ParseResult.Invalid(
                IsoReasonCode.FF01,
                "ISO 20022 pacs.008 XSD validation failed: " + details
            );
        }
    }

    private ParseResult mapToDomain(Document document) {
        FIToFICustomerCreditTransferV08 transfer = document.getFIToFICstmrCdtTrf();
        GroupHeader93 groupHeader = transfer.getGrpHdr();
        List<CreditTransferTransaction39> transactions = transfer.getCdtTrfTxInf();

        // Enforce single-transaction clearing mode and verify <NbOfTxs> consistency
        if (!"1".equals(groupHeader.getNbOfTxs()) || transactions.size() != 1) {
            return new ParseResult.Invalid(
                IsoReasonCode.FF01,
                "Expected single-transaction pacs.008 message (NbOfTxs=1), found NbOfTxs=" +
                    groupHeader.getNbOfTxs() + " with " + transactions.size() + " transaction blocks"
            );
        }

        XMLGregorianCalendar creDtTm = groupHeader.getCreDtTm();
        if (creDtTm.getTimezone() == DatatypeConstants.FIELD_UNDEFINED) {
            return new ParseResult.Invalid(
                IsoReasonCode.FF01,
                "GroupHeader CreDtTm must specify an explicit UTC or numeric timezone offset"
            );
        }

        CreditTransferTransaction39 tx = transactions.getFirst();

        // Mandatory UETR validation for end-to-end idempotency
        String rawUetr = tx.getPmtId().getUETR();
        if (rawUetr == null || rawUetr.isBlank()) {
            return new ParseResult.Invalid(
                IsoReasonCode.FF01,
                "Mandatory ISO 20022 UETR element is missing from PaymentIdentification"
            );
        }

        UUID uetr;
        try {
            uetr = UUID.fromString(rawUetr);
        } catch (IllegalArgumentException e) {
            return new ParseResult.Invalid(
                IsoReasonCode.FF01,
                "Invalid UUID format in UETR element: " + rawUetr
            );
        }

        // Mandatory Interbank Settlement Date (<IntrBkSttlmDt>)
        XMLGregorianCalendar sttlmDt = tx.getIntrBkSttlmDt();
        if (sttlmDt == null) {
            return new ParseResult.Invalid(
                IsoReasonCode.FF01,
                "Mandatory IntrBkSttlmDt (interbank settlement value date) is missing"
            );
        }

        // Mandatory Debtor and Creditor Institution BICFI codes
        String debtorBic = extractBic(tx.getDbtrAgt());
        String creditorBic = extractBic(tx.getCdtrAgt());
        if (debtorBic == null || creditorBic == null) {
            return new ParseResult.Invalid(
                IsoReasonCode.FF01,
                "Both DbtrAgt and CdtrAgt must specify a valid BICFI identifier"
            );
        }

        ActiveCurrencyAndAmount amountElement = tx.getIntrBkSttlmAmt();
        Instant requestedExecutionTime = creDtTm.toGregorianCalendar().toInstant();
        LocalDate valueDate = LocalDate.of(sttlmDt.getYear(), sttlmDt.getMonth(), sttlmDt.getDay());

        PaymentInstruction instruction = new PaymentInstruction(
            groupHeader.getMsgId(),
            tx.getPmtId().getEndToEndId(),
            uetr,
            extractPartyName(tx.getDbtr()),
            debtorBic,
            extractIban(tx.getDbtrAcct()),
            extractPartyName(tx.getCdtr()),
            creditorBic,
            extractIban(tx.getCdtrAcct()),
            amountElement.getValue(),
            amountElement.getCcy(),
            valueDate,
            requestedExecutionTime
        );

        return new ParseResult.Valid(instruction);
    }

    private String extractPartyName(PartyIdentification135 party) {
        return (party != null) ? party.getNm() : null;
    }

    private String extractBic(BranchAndFinancialInstitutionIdentification6 agent) {
        if (agent == null || agent.getFinInstnId() == null) {
            return null;
        }
        return agent.getFinInstnId().getBICFI();
    }

    private String extractIban(CashAccount38 account) {
        if (account == null || account.getId() == null) {
            return null;
        }
        return account.getId().getIBAN();
    }

    /**
     * Exhaustive algebraic result of parsing and validating an ISO 20022 {@code pacs.008} message.
     */
    public sealed interface ParseResult permits ParseResult.Valid, ParseResult.Invalid {

        /**
         * Represents a syntactically and structurally valid ISO 20022 payment instruction.
         *
         * @param instruction normalized immutable domain instruction
         */
        record Valid(PaymentInstruction instruction) implements ParseResult {
            public Valid {
                Objects.requireNonNull(instruction, "instruction must not be null");
            }
        }

        /**
         * Represents an invalid XML payload rejected with ISO 20022 reason code {@link IsoReasonCode#FF01}.
         *
         * @param reasonCode   standardized rejection code ({@code FF01})
         * @param errorMessage diagnostic details for audit logging and Dead Letter Queue routing
         */
        record Invalid(IsoReasonCode reasonCode, String errorMessage) implements ParseResult {
            public Invalid {

                Objects.requireNonNull(reasonCode, "reasonCode must not be null");
                Objects.requireNonNull(errorMessage, "errorMessage must not be null");
            }
        }
    }
}
