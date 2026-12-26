package com.clearing.core.engine;

import com.clearing.core.domain.AccountSnapshot;
import com.clearing.core.domain.ClearingDecision;
import com.clearing.core.domain.IsoReasonCode;
import com.clearing.core.domain.PaymentInstruction;
import com.clearing.core.math.MoneyMath;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;

/**
 * Pure, deterministic business rules engine responsible for evaluating interbank
 * payment instructions inside the Functional Core.
 *
 * <p>Strictly adheres to Functional Core constraints:
 * <ul>
 *   <li>Zero framework annotations ({@code @Service}, {@code @Transactional}, etc.)</li>
 *   <li>Zero I/O, database calls, or network requests</li>
 *   <li>Zero non-deterministic clock calls ({@code evaluationTime} is explicitly injected)</li>
 *   <li>100% deterministic output for any given tuple of immutable inputs</li>
 * </ul>
 */
public final class ClearingEngine {

    private final FeeCalculator feeCalculator;
    private final SanctionsEvaluator sanctionsEvaluator;

    /**
     * Constructs a clearing engine with explicit pure collaborators.
     *
     * @param feeCalculator      deterministic clearing fee calculator
     * @param sanctionsEvaluator deterministic AML/Sanctions screening evaluator
     */
    public ClearingEngine(FeeCalculator feeCalculator, SanctionsEvaluator sanctionsEvaluator) {
        this.feeCalculator = Objects.requireNonNull(feeCalculator, "feeCalculator must not be null");
        this.sanctionsEvaluator = Objects.requireNonNull(sanctionsEvaluator, "sanctionsEvaluator must not be null");
    }

    /**
     * Evaluates a single interbank {@link PaymentInstruction} against compliance rules,
     * account operational status, currency compatibility, and available liquidity.
     *
     * @param instruction    normalized ISO 20022 payment instruction
     * @param debtorAccount  point-in-time snapshot of the originating debtor account
     * @param sanctionedIbans immutable set of blocked/sanctioned IBANs
     * @param evaluationTime deterministic UTC timestamp injected by the Imperative Shell
     * @return {@link ClearingDecision.Approved} if all checks pass, or {@link ClearingDecision.Rejected}
     *         carrying the exact ISO 20022 reason code
     */
    public ClearingDecision evaluate(
            PaymentInstruction instruction,
            AccountSnapshot debtorAccount,
            Set<String> sanctionedIbans,
            Instant evaluationTime) {

        Objects.requireNonNull(instruction, "instruction must not be null");
        Objects.requireNonNull(debtorAccount, "debtorAccount must not be null");
        Objects.requireNonNull(sanctionedIbans, "sanctionedIbans must not be null");
        Objects.requireNonNull(evaluationTime, "evaluationTime must not be null");

        // 1. Structural & Monetary Invariant Check (Principal amount must be strictly positive)
        if (instruction.amount().compareTo(BigDecimal.ZERO) <= 0) {
            return new ClearingDecision.Rejected(
                instruction.messageId(),
                instruction.uetr(),
                IsoReasonCode.FF01,
                "Settlement principal amount must be strictly greater than zero",
                evaluationTime
            );
        }

        // 2. Account Currency & Ownership Alignment Check
        if (!debtorAccount.currency().equals(instruction.currency())) {
            return new ClearingDecision.Rejected(
                instruction.messageId(),
                instruction.uetr(),
                IsoReasonCode.FF01,
                "Instruction currency (" + instruction.currency() +
                    ") does not match debtor account currency (" + debtorAccount.currency() + ")",
                evaluationTime
            );
        }

        // 3. Regulatory AML / Sanctions Screening (OFAC / EU / UN)
        if (sanctionsEvaluator.isSanctioned(instruction, sanctionedIbans)) {
            return new ClearingDecision.Rejected(
                instruction.messageId(),
                instruction.uetr(),
                IsoReasonCode.RR04,
                "Payment blocked due to positive AML/Sanctions regulatory watchlist match",
                evaluationTime
            );
        }

        // 4. Debtor Account Operational Status Check
        if (!debtorAccount.isActive()) {
            return new ClearingDecision.Rejected(
                instruction.messageId(),
                instruction.uetr(),
                IsoReasonCode.AC04,
                "Debtor account is not active (status: " + debtorAccount.status() + ")",
                evaluationTime
            );
        }

        // 5. Fee Computation (Banker's Rounding HALF_EVEN) & Liquidity Verification
        BigDecimal normalizedPrincipal = MoneyMath.roundForCurrency(instruction.amount(), instruction.currency());
        BigDecimal appliedFee = feeCalculator.calculateFee(normalizedPrincipal, instruction.currency());
        BigDecimal totalDebitAmount = normalizedPrincipal.add(appliedFee);

        if (debtorAccount.availableBalance().compareTo(totalDebitAmount) < 0) {
            return new ClearingDecision.Rejected(
                instruction.messageId(),
                instruction.uetr(),
                IsoReasonCode.AM04,
                "Insufficient available liquidity to cover principal and clearing fee",
                evaluationTime
            );
        }

        return new ClearingDecision.Approved(
            instruction.messageId(),
            instruction.uetr(),
            normalizedPrincipal,
            appliedFee,
            totalDebitAmount,
            instruction.currency(),
            evaluationTime
        );
    }
}
