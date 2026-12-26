package com.clearing.core.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Exhaustive algebraic outcome produced by the Functional Core when evaluating
 * an interbank {@link PaymentInstruction}.
 *
 * <p>Modeled as a Java 21 {@code sealed interface} so downstream consumers in the
 * Imperative Shell are forced by the compiler to handle both {@link Approved} and
 * {@link Rejected} outcomes without defensive null checks or unreachable branches.</p>
 */
public sealed interface ClearingDecision permits
    ClearingDecision.Approved,
    ClearingDecision.Rejected {

    /**
     * ISO 20022 Group Header Message Identification ({@code <MsgId>}).
     *
     * @return originating message identifier
     */
    String messageId();

    /**
     * Unique End-to-End Transaction Reference ({@code <UETR>}).
     *
     * @return end-to-end UUID correlation key
     */
    UUID uetr();

    /**
     * Deterministic UTC timestamp at which the clearing evaluation occurred.
     *
     * @return evaluation timestamp injected into the Functional Core
     */
    Instant decidedAt();

    /**
     * Represents a payment instruction that passed all structural, compliance (AML/Sanctions),
     * account-status, and liquidity checks, and is cleared for central bank settlement.
     *
     * @param messageId           ISO 20022 Message Identification ({@code <MsgId>})
     * @param uetr                Unique End-to-End Transaction Reference ({@code <UETR>})
     * @param principalAmount     Net interbank settlement principal amount
     * @param appliedFee          Calculated clearing fee rounded via {@code RoundingMode.HALF_EVEN}
     * @param totalDebitAmount    Total liquidity reserved from debtor ({@code principalAmount + appliedFee})
     * @param currency            ISO 4217 three-letter currency code
     * @param decidedAt           UTC timestamp of approval
     */
    record Approved(
        String messageId,
        UUID uetr,
        BigDecimal principalAmount,
        BigDecimal appliedFee,
        BigDecimal totalDebitAmount,
        String currency,
        Instant decidedAt
    ) implements ClearingDecision {

        public Approved {
            Objects.requireNonNull(messageId, "messageId must not be null");
            Objects.requireNonNull(uetr, "uetr must not be null");
            Objects.requireNonNull(principalAmount, "principalAmount must not be null");
            Objects.requireNonNull(appliedFee, "appliedFee must not be null");
            Objects.requireNonNull(totalDebitAmount, "totalDebitAmount must not be null");
            Objects.requireNonNull(currency, "currency must not be null");
            Objects.requireNonNull(decidedAt, "decidedAt must not be null");
        }
    }

    /**
     * Represents a payment instruction rejected by the Functional Core with a standardized
     * ISO 20022 external status reason code ({@code AC04}, {@code AM04}, {@code RR04}, {@code FF01}).
     *
     * @param messageId   ISO 20022 Message Identification ({@code <MsgId>})
     * @param uetr        Unique End-to-End Transaction Reference ({@code <UETR>})
     * @param reasonCode  Standardized ISO 20022 rejection reason code
     * @param description Human-readable diagnostic explanation for audit and {@code pacs.002} reporting
     * @param decidedAt   UTC timestamp of rejection
     */
    record Rejected(
        String messageId,
        UUID uetr,
        IsoReasonCode reasonCode,
        String description,
        Instant decidedAt
    ) implements ClearingDecision {

        public Rejected {
            Objects.requireNonNull(messageId, "messageId must not be null");
            Objects.requireNonNull(uetr, "uetr must not be null");
            Objects.requireNonNull(reasonCode, "reasonCode must not be null");
            Objects.requireNonNull(description, "description must not be null");
            Objects.requireNonNull(decidedAt, "decidedAt must not be null");
        }
    }
}
