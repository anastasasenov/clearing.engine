package com.clearing.core.engine;

import com.clearing.core.math.MoneyMath;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * Deterministic tiered clearing fee calculator for interbank credit transfers.
 *
 * <p>Applies a two-tier fee schedule:
 * <ul>
 *   <li><b>Standard Tier ({@code amount < 10,000.00}):</b> Fixed flat clearing fee of {@code 0.50} units,
 *       scaled to the target ISO 4217 currency precision.</li>
 *   <li><b>High-Value Tier ({@code amount >= 10,000.00}):</b> Basis-point percentage fee of {@code 0.10%}
 *       ({@code 0.001}), computed via {@link MoneyMath#calculatePercentageFee} using
 *       {@code RoundingMode.HALF_EVEN} (Banker's Rounding).</li>
 * </ul>
 *
 * <p>All boundary comparisons ({@code >= 10,000.00}) and rounding operations are strictly
 * deterministic and verified via combinatorial unit tests and PITest mutation testing.</p>
 */
public final class FeeCalculator {

    static final BigDecimal HIGH_VALUE_THRESHOLD = new BigDecimal("10000.00");
    static final BigDecimal STANDARD_FLAT_FEE = new BigDecimal("0.50");
    static final BigDecimal HIGH_VALUE_FEE_RATE = new BigDecimal("0.001"); // 10 bps (0.10%)

    /**
     * Calculates the clearing fee for a given principal amount and ISO 4217 currency code.
     *
     * @param principalAmount positive interbank settlement principal amount
     * @param currencyCode    ISO 4217 three-letter currency code (e.g., "EUR", "BGN", "JPY")
     * @return calculated fee rounded according to {@code RoundingMode.HALF_EVEN} and currency scale
     * @throws NullPointerException     if {@code principalAmount} or {@code currencyCode} is null
     * @throws IllegalArgumentException if {@code principalAmount} is less than or equal to zero
     */
    public BigDecimal calculateFee(BigDecimal principalAmount, String currencyCode) {
        Objects.requireNonNull(principalAmount, "principalAmount must not be null");
        Objects.requireNonNull(currencyCode, "currencyCode must not be null");

        if (principalAmount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("principalAmount must be strictly positive");
        }

        // Exact boundary condition: amounts >= 10,000.00 trigger the 10 bps percentage fee
        if (principalAmount.compareTo(HIGH_VALUE_THRESHOLD) >= 0) {
            return MoneyMath.calculatePercentageFee(principalAmount, HIGH_VALUE_FEE_RATE, currencyCode);
        }

        return MoneyMath.roundForCurrency(STANDARD_FLAT_FEE, currencyCode);
    }
}
