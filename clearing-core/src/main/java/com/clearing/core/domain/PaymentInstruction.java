package com.clearing.core.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable domain representation of an interbank customer credit transfer
 * mapped from an ISO 20022 {@code pacs.008.001.08} message.
 *
 * <p>Acts as the clean Anti-Corruption Layer (ACL) boundary model inside the
 * Functional Core, completely decoupled from generated JAXB XML classes.</p>
 *
 * @param messageId              ISO 20022 Group Header Message Identification ({@code <MsgId>})
 * @param endToEndId             Originating customer End-to-End Identification ({@code <EndToEndId>})
 * @param uetr                   Unique End-to-End Transaction Reference ({@code <UETR>}) for idempotency
 * @param debtorName             Full legal name of the originating debtor (optional for IBAN-only checks)
 * @param debtorBic              ISO 9362 BICFI of the debtor financial institution
 * @param debtorIban             ISO 13616 IBAN of the debtor account
 * @param creditorName           Full legal name of the beneficiary creditor
 * @param creditorBic            ISO 9362 BICFI of the creditor financial institution
 * @param creditorIban           ISO 13616 IBAN of the creditor account
 * @param amount                 Interbank settlement principal amount ({@code <IntrBkSttlmAmt>})
 * @param currency               ISO 4217 three-letter currency code (e.g., "EUR", "BGN")
 * @param valueDate              Requested interbank settlement date ({@code <IntrBkSttlmDt>})
 * @param requestedExecutionTime UTC timestamp when the instruction was created ({@code <CreDtTm>})
 */
public record PaymentInstruction(
    String messageId,
    String endToEndId,
    UUID uetr,
    String debtorName,
    String debtorBic,
    String debtorIban,
    String creditorName,
    String creditorBic,
    String creditorIban,
    BigDecimal amount,
    String currency,
    LocalDate valueDate,
    Instant requestedExecutionTime
) {

    /**
     * Compact canonical constructor enforcing structural non-null invariants
     * for mandatory ISO 20022 clearing attributes.
     */
    public PaymentInstruction {
        Objects.requireNonNull(messageId, "messageId must not be null");
        Objects.requireNonNull(endToEndId, "endToEndId must not be null");
        Objects.requireNonNull(uetr, "uetr must not be null");
        Objects.requireNonNull(debtorBic, "debtorBic must not be null");
        Objects.requireNonNull(creditorBic, "creditorBic must not be null");
        Objects.requireNonNull(amount, "amount must not be null");
        Objects.requireNonNull(currency, "currency must not be null");
        Objects.requireNonNull(valueDate, "valueDate must not be null");
        Objects.requireNonNull(requestedExecutionTime, "requestedExecutionTime must not be null");
    }
}
