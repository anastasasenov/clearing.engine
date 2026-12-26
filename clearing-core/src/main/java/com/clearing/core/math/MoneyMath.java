package com.clearing.core.math;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.Currency;
import java.util.Objects;

/**
 * Centralized, pure financial arithmetic utility enforcing institutional banking
 * precision standards across the Functional Core.
 *
 * <p>Key financial invariants enforced by this class:
 * <ul>
 *   <li><b>Banker's Rounding ({@link RoundingMode#HALF_EVEN}):</b> Eliminates systematic upward
 *       statistical bias across millions of high-throughput clearing transactions.</li>
 *   <li><b>34-Digit Intermediate Precision ({@link MathContext#DECIMAL128}):</b> Prevents premature
 *       truncation during percentage fee and foreign-exchange rate multiplications.</li>
 *   <li><b>ISO 4217 Currency Scale Compliance:</b> Dynamically resolves minor unit fraction digits
 *       per currency (e.g., 2 decimals for EUR/BGN/USD, 0 decimals for JPY, 3 decimals for KWD)
 *       and rejects non-monetary pseudo-currencies (e.g., XAU, XTS) whose fraction digits are {@code -1}.</li>
 * </ul>
 */
public final class MoneyMath {

    /**
     * Mandatory institutional rounding mode (Banker's Rounding).
     */
    public static final RoundingMode BANKING_ROUNDING = RoundingMode.HALF_EVEN;

    /**
     * High-precision IEEE 754R Decimal128 context (34 significant digits) used for
     * intermediate multiplications prior to final currency rounding.
     */
    public static final MathContext INTERMEDIATE_PRECISION = MathContext.DECIMAL128;

    private MoneyMath() {
        // Utility class; prevent instantiation
    }

    /**
     * Rounds an arbitrary {@link BigDecimal} monetary amount to the official ISO 4217
     * minor unit scale of the specified currency using {@link RoundingMode#HALF_EVEN}.
     *
     * @param amount       exact decimal amount to round
     * @param currencyCode ISO 4217 three-letter currency code (e.g., "EUR", "BGN", "JPY")
     * @return rounded {@link BigDecimal} scaled to the currency's official fraction digits
     * @throws NullPointerException     if {@code amount} or {@code currencyCode} is null
     * @throws IllegalArgumentException if {@code currencyCode} is invalid or represents a non-circulating
     *                                  pseudo-currency without standard fraction digits
     */
    public static BigDecimal roundForCurrency(BigDecimal amount, String currencyCode) {
        Objects.requireNonNull(amount, "amount must not be null");
        Objects.requireNonNull(currencyCode, "currencyCode must not be null");

        Currency currency = Currency.getInstance(currencyCode);
        int scale = currency.getDefaultFractionDigits();

        if (scale < 0) {
            throw new IllegalArgumentException(
                "Currency does not support standard decimal fraction digits: " + currencyCode
            );
        }

        return amount.setScale(scale, BANKING_ROUNDING);
    }

    /**
     * Computes a percentage or basis-point fee using 34-digit intermediate precision
     * and applies final {@link RoundingMode#HALF_EVEN} scaling for the target currency.
     *
     * @param principal    base monetary principal amount
     * @param rate         decimal fee rate (e.g., {@code 0.001} for 10 bps / 0.10%)
     * @param currencyCode ISO 4217 three-letter currency code
     * @return rounded fee amount
     * @throws NullPointerException     if any argument is null
     * @throws IllegalArgumentException if {@code principal} or {@code rate} is negative
     */
    public static BigDecimal calculatePercentageFee(
            BigDecimal principal,
            BigDecimal rate,
            String currencyCode) {

        Objects.requireNonNull(principal, "principal must not be null");
        Objects.requireNonNull(rate, "rate must not be null");
        Objects.requireNonNull(currencyCode, "currencyCode must not be null");

        if (principal.compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalArgumentException("principal must not be negative");
        }
        if (rate.compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalArgumentException("rate must not be negative");
        }

        BigDecimal rawFee = principal.multiply(rate, INTERMEDIATE_PRECISION);
        return roundForCurrency(rawFee, currencyCode);
    }

    /**
     * Converts a source monetary amount into a target currency using a direct foreign-exchange
     * rate with 34-digit intermediate precision and final {@link RoundingMode#HALF_EVEN} scaling.
     *
     * @param sourceAmount       exact monetary amount in the source currency
     * @param fxRate             strictly positive foreign-exchange conversion rate
     * @param targetCurrencyCode ISO 4217 three-letter target currency code
     * @return converted and rounded monetary amount in the target currency
     * @throws NullPointerException     if any argument is null
     * @throws IllegalArgumentException if {@code sourceAmount} is negative or {@code fxRate} is non-positive
     */
    public static BigDecimal convertFx(
            BigDecimal sourceAmount,
            BigDecimal fxRate,
            String targetCurrencyCode) {

        Objects.requireNonNull(sourceAmount, "sourceAmount must not be null");
        Objects.requireNonNull(fxRate, "fxRate must not be null");
        Objects.requireNonNull(targetCurrencyCode, "targetCurrencyCode must not be null");

        if (sourceAmount.compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalArgumentException("sourceAmount must not be negative");
        }
        if (fxRate.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("fxRate must be strictly positive");
        }

        BigDecimal rawConverted = sourceAmount.multiply(fxRate, INTERMEDIATE_PRECISION);
        return roundForCurrency(rawConverted, targetCurrencyCode);
    }
}

