package com.clearing.core.math;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Exhaustive boundary and mutation-killing unit test suite for {@link MoneyMath}.
 *
 * <p>Verifies institutional financial precision invariants:
 * <ul>
 *   <li><b>Banker's Rounding ({@code HALF_EVEN}):</b> Midpoint values (.xx5) round toward
 *       the nearest even digit, eliminating upward drift across high-volume clearing cycles.</li>
 *   <li><b>ISO 4217 Currency Scale Enforcement:</b> Correctly resolves 2-decimal (EUR, BGN),
 *       0-decimal (JPY), and 3-decimal (KWD) currencies while rejecting pseudo-currencies (XAU, XTS).</li>
 *   <li><b>Boundary &amp; Guard Validation:</b> Kills all PITest conditional boundary mutators
 *       ({@code < 0} vs {@code <= 0}) across {@code roundForCurrency}, {@code calculatePercentageFee},
 *       and {@code convertFx}.</li>
 * </ul>
 */
class MoneyMathTest {

    @ParameterizedTest(name = "Raw={0} {1} -> Rounded={2}")
    @CsvSource({
        // Positive HALF_EVEN midpoints (2 decimal places - EUR / BGN)
        "10.005,   EUR, 10.00", // Preceding 0 is even -> stays 0
        "10.015,   EUR, 10.02", // Preceding 1 is odd  -> rounds to 2
        "10.025,   BGN, 10.02", // Preceding 2 is even -> stays 2
        "10.035,   BGN, 10.04", // Preceding 3 is odd  -> rounds to 4

        // Non-midpoint values (standard nearest neighbor)
        "10.004,   EUR, 10.00",
        "10.006,   EUR, 10.01",
        "10.0051,  EUR, 10.01",

        // Negative HALF_EVEN midpoints (symmetric behavior)
        "-10.005,  EUR, -10.00",
        "-10.015,  EUR, -10.02",

        // Zero value
        "0.0000,   EUR, 0.00",

        // Zero-decimal currency (JPY)
        "100.5,    JPY, 100",
        "101.5,    JPY, 102",

        // Three-decimal currency (KWD)
        "10.0005,  KWD, 10.000",
        "10.0015,  KWD, 10.002"
    })
    @DisplayName("roundForCurrency applies Banker's Rounding (HALF_EVEN) and ISO 4217 currency scales")
    void shouldRoundForCurrencyUsingBankersRounding(
            String rawAmountStr,
            String currencyCode,
            String expectedRoundedStr) {

        BigDecimal rawAmount = new BigDecimal(rawAmountStr);
        BigDecimal expected = new BigDecimal(expectedRoundedStr);

        BigDecimal actual = MoneyMath.roundForCurrency(rawAmount, currencyCode);

        assertEquals(expected, actual);
        assertEquals(expected.scale(), actual.scale());
    }

    @Test
    @DisplayName("Banker's Rounding eliminates systematic upward bias across symmetric midpoint series")
    void shouldEliminateSystematicBiasAcrossMidpointSeries() {
        List<BigDecimal> rawSeries = List.of(
            new BigDecimal("10.005"),
            new BigDecimal("10.015"),
            new BigDecimal("10.025"),
            new BigDecimal("10.035")
        );

        // Exact mathematical sum = 40.080
        BigDecimal roundedSum = rawSeries.stream()
            .map(amount -> MoneyMath.roundForCurrency(amount, "EUR"))
            .reduce(BigDecimal.ZERO, BigDecimal::add);

        assertEquals(new BigDecimal("40.08"), roundedSum);
    }

    @ParameterizedTest(name = "Non-circulating pseudo-currency={0}")
    @ValueSource(strings = {"XAU", "XAG", "XTS", "XXX"})
    @DisplayName("roundForCurrency rejects ISO 4217 pseudo-currencies lacking standard minor units")
    void shouldRejectPseudoCurrenciesWithoutFractionDigits(String pseudoCurrency) {
        IllegalArgumentException ex = assertThrows(
            IllegalArgumentException.class,
            () -> MoneyMath.roundForCurrency(new BigDecimal("100.00"), pseudoCurrency)
        );

        assertEquals(
            "Currency does not support standard decimal fraction digits: " + pseudoCurrency,
            ex.getMessage()
        );
    }

    @Test
    @DisplayName("roundForCurrency rejects unknown currency codes and null arguments")
    void shouldRejectInvalidOrNullArgumentsInRoundForCurrency() {
        assertThrows(
            IllegalArgumentException.class,
            () -> MoneyMath.roundForCurrency(new BigDecimal("10.00"), "INVALID")
        );

        NullPointerException nullAmountEx = assertThrows(
            NullPointerException.class,
            () -> MoneyMath.roundForCurrency(null, "EUR")
        );
        assertEquals("amount must not be null", nullAmountEx.getMessage());

        NullPointerException nullCcyEx = assertThrows(
            NullPointerException.class,
            () -> MoneyMath.roundForCurrency(new BigDecimal("10.00"), null)
        );
        assertEquals("currencyCode must not be null", nullCcyEx.getMessage());
    }

    @ParameterizedTest(name = "Principal={0}, Rate={1}, Ccy={2} -> Fee={3}")
    @CsvSource({
        "0.00,     0.001, EUR, 0.00",   // Boundary: zero principal allowed
        "1000.00,  0.000, EUR, 0.00",   // Boundary: zero rate allowed
        "10005.00, 0.001, EUR, 10.00",  // Midpoint 10.005 -> 10.00
        "10015.00, 0.001, EUR, 10.02",  // Midpoint 10.015 -> 10.02
        "33333.33, 0.0015, EUR, 50.00"  // 49.999995 -> 50.00
    })
    @DisplayName("calculatePercentageFee computes exact fees with DECIMAL128 precision and HALF_EVEN")
    void shouldCalculatePercentageFeeAccurately(
            String principalStr,
            String rateStr,
            String currencyCode,
            String expectedFeeStr) {

        BigDecimal actual = MoneyMath.calculatePercentageFee(
            new BigDecimal(principalStr),
            new BigDecimal(rateStr),
            currencyCode
        );

        assertEquals(new BigDecimal(expectedFeeStr), actual);
    }

    @Test
    @DisplayName("calculatePercentageFee rejects negative principal, negative rate, or null arguments")
    void shouldValidateArgumentsInCalculatePercentageFee() {
        IllegalArgumentException negPrincipalEx = assertThrows(
            IllegalArgumentException.class,
            () -> MoneyMath.calculatePercentageFee(new BigDecimal("-0.01"), new BigDecimal("0.01"), "EUR")
        );
        assertEquals("principal must not be negative", negPrincipalEx.getMessage());

        IllegalArgumentException negRateEx = assertThrows(
            IllegalArgumentException.class,
            () -> MoneyMath.calculatePercentageFee(new BigDecimal("100.00"), new BigDecimal("-0.001"), "EUR")
        );
        assertEquals("rate must not be negative", negRateEx.getMessage());

        assertThrows(
            NullPointerException.class,
            () -> MoneyMath.calculatePercentageFee(null, BigDecimal.ONE, "EUR")
        );
        assertThrows(
            NullPointerException.class,
            () -> MoneyMath.calculatePercentageFee(BigDecimal.ONE, null, "EUR")
        );
        assertThrows(
            NullPointerException.class,
            () -> MoneyMath.calculatePercentageFee(BigDecimal.ONE, BigDecimal.ONE, null)
        );
    }

    @ParameterizedTest(name = "Source={0} * FX={1} -> Target {2}={3}")
    @CsvSource({
        // Fixed EUR/BGN peg (1.95583)
        "100.00,   1.95583, BGN, 195.58",
        // Zero source amount boundary allowed
        "0.00,     1.95583, BGN, 0.00",
        // Midpoint FX conversion (10.00 * 1.0005 = 10.005 -> 10.00)
        "10.00,    1.0005,  EUR, 10.00",
        // Midpoint FX conversion (10.00 * 1.0015 = 10.015 -> 10.02)
        "10.00,    1.0015,  EUR, 10.02",
        // Conversion to zero-decimal currency (EUR -> JPY)
        "100.00,   162.455, JPY, 16246"
    })
    @DisplayName("convertFx converts cross-currency amounts using DECIMAL128 and HALF_EVEN")
    void shouldConvertFxAccurately(
            String sourceAmountStr,
            String fxRateStr,
            String targetCurrency,
            String expectedTargetStr) {

        BigDecimal actual = MoneyMath.convertFx(
            new BigDecimal(sourceAmountStr),
            new BigDecimal(fxRateStr),
            targetCurrency
        );

        assertEquals(new BigDecimal(expectedTargetStr), actual);
    }

    @Test
    @DisplayName("convertFx rejects negative source amount, non-positive FX rate, or null arguments")
    void shouldValidateArgumentsInConvertFx() {
        IllegalArgumentException negSourceEx = assertThrows(
            IllegalArgumentException.class,
            () -> MoneyMath.convertFx(new BigDecimal("-0.01"), new BigDecimal("1.95583"), "BGN")
        );
        assertEquals("sourceAmount must not be negative", negSourceEx.getMessage());

        IllegalArgumentException zeroRateEx = assertThrows(
            IllegalArgumentException.class,
            () -> MoneyMath.convertFx(new BigDecimal("100.00"), BigDecimal.ZERO, "BGN")
        );
        assertEquals("fxRate must be strictly positive", zeroRateEx.getMessage());

        IllegalArgumentException negRateEx = assertThrows(
            IllegalArgumentException.class,
            () -> MoneyMath.convertFx(new BigDecimal("100.00"), new BigDecimal("-1.00"), "BGN")
        );
        assertEquals("fxRate must be strictly positive", negRateEx.getMessage());

        assertThrows(
            NullPointerException.class,
            () -> MoneyMath.convertFx(null, BigDecimal.ONE, "EUR")
        );
        assertThrows(
            NullPointerException.class,
            () -> MoneyMath.convertFx(BigDecimal.ONE, null, "EUR")
        );
        assertThrows(
            NullPointerException.class,
            () -> MoneyMath.convertFx(BigDecimal.ONE, BigDecimal.ONE, null)
        );
    }
}
