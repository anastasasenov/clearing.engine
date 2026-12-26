package com.clearing.core.iso20022;

import com.clearing.core.domain.ClearingDecision;
import com.clearing.core.iso20022.generated.pacs002.Document;
import com.clearing.core.iso20022.generated.pacs002.ExternalPaymentTransactionStatus1Code;
import com.clearing.core.iso20022.generated.pacs002.ExternalStatusReason1Code;
import com.clearing.core.iso20022.generated.pacs002.FIToFIPaymentStatusReportV10;
import com.clearing.core.iso20022.generated.pacs002.GroupHeader91;
import com.clearing.core.iso20022.generated.pacs002.ObjectFactory;
import com.clearing.core.iso20022.generated.pacs002.OriginalGroupHeader17;
import com.clearing.core.iso20022.generated.pacs002.PaymentTransaction110;
import com.clearing.core.iso20022.generated.pacs002.StatusReason6Choice;
import com.clearing.core.iso20022.generated.pacs002.StatusReasonInformation12;
import jakarta.xml.bind.JAXBContext;
import jakarta.xml.bind.JAXBException;
import jakarta.xml.bind.Marshaller;
import org.xml.sax.SAXException;

import javax.xml.XMLConstants;
import javax.xml.datatype.DatatypeConfigurationException;
import javax.xml.datatype.DatatypeFactory;
import javax.xml.datatype.XMLGregorianCalendar;
import javax.xml.validation.Schema;
import javax.xml.validation.SchemaFactory;
import java.io.StringWriter;
import java.net.URL;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.GregorianCalendar;
import java.util.Objects;

/**
 * Deterministic serializer and W3C XSD validator for outbound ISO 20022
 * {@code pacs.002.001.10} ({@code FIToFIPaymentStatusReportV10}) status messages.
 *
 * <p>Guarantees:
 * <ul>
 *   <li><b>100% Determinism:</b> Requires explicit {@code statusMessageId} and {@code creationTime}
 *       arguments rather than calling {@code UUID.randomUUID()} or {@code Instant.now()}.</li>
 *   <li><b>Strict Outbound XSD Validation:</b> Every generated XML payload is validated against
 *       {@code pacs.002.001.10.xsd} during marshalling before leaving the Functional Core.</li>
 *   <li><b>ISO 20022 Length Compliance:</b> Safely truncates human-readable diagnostic descriptions
 *       to the 105-character maximum enforced by {@code Max105Text} in {@code <AddtlInf>}.</li>
 * </ul>
 */
public final class Iso20022Pacs002Builder {

    private static final String ORIGINAL_MESSAGE_NAME_ID = "pacs.008.001.08";
    private static final String STATUS_ACCEPTED = "ACCP";
    private static final String STATUS_REJECTED = "RJCT";
    private static final int MAX_ADDITIONAL_INFO_LENGTH = 105;

    private final JAXBContext jaxbContext;
    private final Schema pacs002Schema;
    private final DatatypeFactory datatypeFactory;
    private final ObjectFactory objectFactory;

    /**
     * Initializes a thread-safe JAXB context and pre-compiled W3C XML Schema validator
     * for {@code pacs.002.001.10.xsd}.
     *
     * @param xsdResourceUrl classpath or file URL pointing to {@code pacs.002.001.10.xsd}
     * @throws NullPointerException  if {@code xsdResourceUrl} is null
     * @throws IllegalStateException if the JAXB context, XSD schema, or DatatypeFactory fails to initialize
     */
    public Iso20022Pacs002Builder(URL xsdResourceUrl) {
        Objects.requireNonNull(xsdResourceUrl, "xsdResourceUrl must not be null");
        try {
            this.jaxbContext = JAXBContext.newInstance(Document.class);
            SchemaFactory schemaFactory = SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI);
            schemaFactory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            schemaFactory.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            this.pacs002Schema = schemaFactory.newSchema(xsdResourceUrl);
            this.datatypeFactory = DatatypeFactory.newInstance();
            this.objectFactory = new ObjectFactory();
        } catch (JAXBException | SAXException | DatatypeConfigurationException e) {
            throw new IllegalStateException("Failed to initialize ISO 20022 pacs.002 JAXB context or XSD schema", e);
        }
    }

    /**
     * Builds and XSD-validates an ISO 20022 {@code pacs.002.001.10} XML status report
     * from a deterministic {@link ClearingDecision}.
     *
     * @param decision        evaluated clearing decision ({@link ClearingDecision.Approved} or {@link ClearingDecision.Rejected})
     * @param statusMessageId unique ISO 20022 identifier for this outbound status report (max 35 chars)
     * @param creationTime    deterministic UTC timestamp injected by the Imperative Shell
     * @return valid UTF-8 XML string conforming to {@code urn:iso:std:iso:20022:tech:xsd:pacs.002.001.10}
     * @throws NullPointerException     if any argument is null
     * @throws IllegalArgumentException if {@code statusMessageId} is blank or exceeds 35 characters
     * @throws IllegalStateException    if generated XML violates {@code pacs.002.001.10.xsd}
     */
    public String buildStatusReport(
            ClearingDecision decision,
            String statusMessageId,
            Instant creationTime) {

        Objects.requireNonNull(decision, "decision must not be null");
        Objects.requireNonNull(statusMessageId, "statusMessageId must not be null");
        Objects.requireNonNull(creationTime, "creationTime must not be null");

        if (statusMessageId.isBlank() || statusMessageId.length() > 35) {
            throw new IllegalArgumentException(
                "statusMessageId must be between 1 and 35 characters: " + statusMessageId
            );
        }

        GroupHeader91 groupHeader = new GroupHeader91();
        groupHeader.setMsgId(statusMessageId);
        groupHeader.setCreDtTm(toUtcXmlCalendar(creationTime));

        OriginalGroupHeader17 originalGroupInfo = new OriginalGroupHeader17();
        originalGroupInfo.setOrgnlMsgId(decision.messageId());
        originalGroupInfo.setOrgnlMsgNmId(ORIGINAL_MESSAGE_NAME_ID);

        PaymentTransaction110 txStatus = new PaymentTransaction110();
        txStatus.setOrgnlUETR(decision.uetr().toString());

        switch (decision) {
            case ClearingDecision.Approved approved -> {
                txStatus.setTxSts(ExternalPaymentTransactionStatus1Code.fromValue(STATUS_ACCEPTED));
                txStatus.setAccptncDtTm(toUtcXmlCalendar(approved.decidedAt()));
            }
            case ClearingDecision.Rejected rejected -> {
                txStatus.setTxSts(ExternalPaymentTransactionStatus1Code.fromValue(STATUS_REJECTED));

                StatusReason6Choice reasonChoice = new StatusReason6Choice();
                reasonChoice.setCd(ExternalStatusReason1Code.fromValue(rejected.reasonCode().name()));

                StatusReasonInformation12 reasonInfo = new StatusReasonInformation12();
                reasonInfo.setRsn(reasonChoice);
                reasonInfo.getAddtlInf().add(truncateAdditionalInfo(rejected.description()));

                txStatus.getStsRsnInf().add(reasonInfo);
            }
        }

        FIToFIPaymentStatusReportV10 report = new FIToFIPaymentStatusReportV10();
        report.setGrpHdr(groupHeader);
        report.getOrgnlGrpInfAndSts().add(originalGroupInfo);
        report.getTxInfAndSts().add(txStatus);

        Document document = new Document();
        document.setFIToFIPmtStsRpt(report);

        return marshalAndValidate(document);
    }

    private String marshalAndValidate(Document document) {
        try {
            Marshaller marshaller = jaxbContext.createMarshaller();
            marshaller.setSchema(pacs002Schema);
            marshaller.setProperty(Marshaller.JAXB_FORMATTED_OUTPUT, Boolean.TRUE);
            marshaller.setProperty(Marshaller.JAXB_ENCODING, "UTF-8");

            StringWriter writer = new StringWriter();
            marshaller.marshal(objectFactory.createDocument(document), writer);
            return writer.toString();
        } catch (JAXBException e) {
            throw new IllegalStateException("Generated ISO 20022 pacs.002 XML failed XSD validation", e);
        }
    }

    private XMLGregorianCalendar toUtcXmlCalendar(Instant instant) {
        ZonedDateTime utcDateTime = instant.atZone(ZoneOffset.UTC);
        GregorianCalendar gregorianCalendar = GregorianCalendar.from(utcDateTime);
        return datatypeFactory.newXMLGregorianCalendar(gregorianCalendar);
    }

    private String truncateAdditionalInfo(String description) {
        if (description.length() <= MAX_ADDITIONAL_INFO_LENGTH) {
            return description;
        }
        return description.substring(0, MAX_ADDITIONAL_INFO_LENGTH);
    }
}
