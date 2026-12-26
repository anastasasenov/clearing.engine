package com.clearing.core.engine;

import com.clearing.core.domain.NettingPosition;
import com.clearing.core.domain.PaymentInstruction;
import com.clearing.core.math.MoneyMath;

import java.math.BigDecimal;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pure, deterministic end-of-day multilateral clearing netting engine.
 *
 * <p>Aggregates all cleared {@link PaymentInstruction} records within a settlement cycle
 * by participant BIC and ISO 4217 currency to compute net multilateral obligations:
 * {@code netAmount = totalInbound - totalOutbound}.</p>
 *
 * <p>Enforces the fundamental clearing conservation law (<b>Zero-Sum Invariant</b>):
 * across all participants for any given currency, the sum of net positions must equal
 * exactly zero. Any discrepancy aborts batch generation immediately.</p>
 */
public final class MultilateralNettingEngine {

    private record ParticipantCurrencyKey(String bic, String currency) {}

    private static final class PositionAccumulator {
        BigDecimal inbound = BigDecimal.ZERO;
        BigDecimal outbound = BigDecimal.ZERO;
        int txCount = 0;
    }

    /**
     * Computes multilateral net settlement positions for a batch of cleared payment instructions.
     *
     * <p>Intra-bank transfers where {@code debtorBic.equals(creditorBic)} require no interbank
     * central bank settlement and are excluded from multilateral netting.</p>
     *
     * @param clearedInstructions immutable list of cleared payment instructions for the cycle
     * @return deterministically ordered list of {@link NettingPosition} entries sorted by currency and BIC
     * @throws NullPointerException     if {@code clearedInstructions} or any element is null
     * @throws IllegalArgumentException if any instruction has a non-positive settlement amount
     * @throws IllegalStateException    if the zero-sum conservation invariant fails for any currency
     */
    public List<NettingPosition> calculateNetPositions(List<PaymentInstruction> clearedInstructions) {
        Objects.requireNonNull(clearedInstructions, "clearedInstructions must not be null");

        if (clearedInstructions.isEmpty()) {
            return List.of();
        }

        Map<ParticipantCurrencyKey, PositionAccumulator> accumulators = new HashMap<>();

        for (PaymentInstruction instruction : clearedInstructions) {
            Objects.requireNonNull(instruction, "instruction element must not be null");

            if (instruction.amount().compareTo(BigDecimal.ZERO) <= 0) {
                throw new IllegalArgumentException(
                    "Cleared instruction amount must be strictly positive: " + instruction.messageId()
                );
            }

            // Intra-bank transfers between accounts at the same BIC require no central bank settlement
            if (instruction.debtorBic().equals(instruction.creditorBic())) {
                continue;
            }

            String currency = instruction.currency();
            BigDecimal normalizedAmount = MoneyMath.roundForCurrency(instruction.amount(), currency);

            // Record outbound obligation for debtor institution
            PositionAccumulator debtorAcc = accumulators.computeIfAbsent(
                new ParticipantCurrencyKey(instruction.debtorBic(), currency),
                k -> new PositionAccumulator()
            );
            debtorAcc.outbound = debtorAcc.outbound.add(normalizedAmount);
            debtorAcc.txCount++;

            // Record inbound entitlement for creditor institution
            PositionAccumulator creditorAcc = accumulators.computeIfAbsent(
                new ParticipantCurrencyKey(instruction.creditorBic(), currency),
                k -> new PositionAccumulator()
            );
            creditorAcc.inbound = creditorAcc.inbound.add(normalizedAmount);
            creditorAcc.txCount++;
        }

        List<NettingPosition> positions = accumulators.entrySet().stream()
            .map(entry -> buildPosition(entry.getKey(), entry.getValue()))
            .sorted(Comparator.comparing(NettingPosition::currency)
                .thenComparing(NettingPosition::participantBic))
            .toList();

        verifyZeroSumInvariant(positions);

        return positions;
    }

    private NettingPosition buildPosition(ParticipantCurrencyKey key, PositionAccumulator acc) {
        BigDecimal totalInbound = MoneyMath.roundForCurrency(acc.inbound, key.currency());
        BigDecimal totalOutbound = MoneyMath.roundForCurrency(acc.outbound, key.currency());
        BigDecimal netAmount = totalInbound.subtract(totalOutbound);

        return new NettingPosition(
            key.bic(),
            key.currency(),
            totalInbound,
            totalOutbound,
            netAmount,
            acc.txCount
        );
    }

    /**
     * Verifies that the sum of all net positions per currency equals exactly zero.
     */
    private void verifyZeroSumInvariant(List<NettingPosition> positions) {
        Map<String, BigDecimal> currencyTotals = new HashMap<>();

        for (NettingPosition position : positions) {
            currencyTotals.merge(position.currency(), position.netAmount(), BigDecimal::add);
        }

        for (Map.Entry<String, BigDecimal> entry : currencyTotals.entrySet()) {
            if (entry.getValue().compareTo(BigDecimal.ZERO) != 0) {
                throw new IllegalStateException(
                    "CRITICAL NETTING INVARIANT VIOLATION: Zero-sum check failed for currency " +
                    entry.getKey() + " with residual imbalance: " + entry.getValue()
                );
            }
        }
    }
}
