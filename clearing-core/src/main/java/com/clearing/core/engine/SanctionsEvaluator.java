package com.clearing.core.engine;

import com.clearing.core.domain.PaymentInstruction;

import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Deterministic AML / Sanctions compliance evaluator inside the Functional Core.
 *
 * <p>Screens both the debtor and creditor account identifiers ({@code IBAN}) of a
 * {@link PaymentInstruction} against an immutable snapshot of sanctioned watchlists
 * (OFAC SDN, EU Consolidated Financial Sanctions, UN Security Council) supplied by
 * the Imperative Shell.</p>
 *
 * <p>Follows a strict <b>fail-closed</b> policy: missing or blank IBAN identifiers
 * are treated as non-compliant and blocked.</p>
 */
public final class SanctionsEvaluator {

    /**
     * Evaluates whether either party in the payment instruction matches a sanctioned IBAN
     * or lacks mandatory account identification.
     *
     * @param instruction     normalized ISO 20022 payment instruction
     * @param sanctionedIbans immutable set of sanctioned IBANs (expected in uppercase canonical format)
     * @return {@code true} if a regulatory match is detected or IBANs are missing/blank;
     *         {@code false} if both parties pass screening cleanly
     * @throws NullPointerException if {@code instruction} or {@code sanctionedIbans} is null
     */
    public boolean isSanctioned(PaymentInstruction instruction, Set<String> sanctionedIbans) {
        Objects.requireNonNull(instruction, "instruction must not be null");
        Objects.requireNonNull(sanctionedIbans, "sanctionedIbans must not be null");

        String debtorIban = normalizeIban(instruction.debtorIban());
        String creditorIban = normalizeIban(instruction.creditorIban());

        // Fail-closed: missing or blank IBANs cannot be cleared through interbank rails
        if (debtorIban == null || creditorIban == null) {
            return true;
        }

        return sanctionedIbans.contains(debtorIban) || sanctionedIbans.contains(creditorIban);
    }

    /**
     * Normalizes an IBAN by stripping internal/external whitespace and converting
     * to uppercase using {@link Locale#ROOT} to prevent locale-dependent casing bugs.
     *
     * @param rawIban raw IBAN string from the payment instruction
     * @return canonical uppercase IBAN without whitespace, or {@code null} if null/blank
     */
    private String normalizeIban(String rawIban) {
        if (rawIban == null || rawIban.isBlank()) {
            return null;
        }
        return rawIban.replaceAll("\\s+", "").toUpperCase(Locale.ROOT);
    }
}
