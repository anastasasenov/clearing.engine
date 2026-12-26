package com.clearing.core.engine;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Dedicated boundary and mutation-killing unit test suite for {@link FeeCalculator}.
 *
 * <p>Targets exact conditional boundary mutators ({@code >= 10000.00} vs {@code > 10000.00},
 * {@code <= 0} vs {@code < 0}), Banker's Rounding ({@code HALF_EVEN}) midpoints, and
 * ISO 4217 multi-currency minor-unit scaling.</p>
 */
class FeeCalculatorTest {

    private FeeCalculator feeCalculator;

    @BeforeEach
    void setUp() {
        feeCalculator = new FeeCalculator();
    }

    @ParameterizedTest(name = "Principal={0} {1} -> ExpectedFee={2}")
    @CsvSource({
        // Minimum positive amounts (Standard flat fee tier)
        "0.01,      EUR, 0.50",
        "1.00,      BGN, 0.50",
        "5000.00,   USD, 0.50",

        // Just below high-value threshold (< 10,000.00 -> flat 0.50)
        "9999.99,   EUR, 0.50",
        "9999.999,  KWD, 0.500",

        // Exact high-value threshold boundary (== 10,000.00 -> 0.10% = 10.00)
        // Kills PITest ConditionalsBoundaryMutator (>= mutated to >)
        "10000.00,  EUR, 10.00",
        "10000.00,  BGN, 10.00",

        // Just above high-value threshold (> 10,000.00 -> 0.10%)
        "10000.01,  EUR, 10.00",
        "25000.00,  EUR, 25.00",

        // Banker's Rounding (HALF_EVEN) midpoint verification:
        // 10,005.00 * 0.001 = 10.005 -> preceding digit 0 is even -> rounds to 10.00
        "10005.00,  EUR, 10.00",
        // 10,015.00 * 0.001 = 10.015 -> preceding digit 1 is odd -> rounds to 10.02
        "10015.00,  EUR, 10.02",
        // 10,025.00 * 0.001 = 10.025 -> preceding digit 2 is even -> rounds to 10.02
        "10025.00,  EUR, 10.02",
        // 10,035.00 * 0.001 = 10.035 -> preceding digit 3 is odd -> rounds to 10.04
        "10035.00,  EUR, 10.04",

        // Multi-currency minor-unit scaling (0-decimal JPY, 3-decimal KWD)
        // 0.50 scaled to 0 decimals under HALF_EVEN rounds to 0 (preceding digit 0 is even)
        "500,       JPY, 0",
        "10000,     JPY, 10",
        "10500,     JPY, 10",
        "11500,     JPY, 12",
        "10005.000, KWD, 10.005"
    })
    @DisplayName("Calculates exact flat or percentage fee across thresholds, currencies, and HALF_EVEN midpoints")
    void shouldCalculateExactFeeAcrossBoundariesAndMidpoints(
            String principalStr,
            String currencyCode,
            String expectedFeeStr) {

        BigDecimal principal = new BigDecimal(principalStr);
        BigDecimal expectedFee = new BigDecimal(expectedFeeStr);

        BigDecimal actualFee = feeCalculator.calculateFee(principal, currencyCode);

        assertEquals(
            expectedFee,
            actualFee,
            () -> "Mismatch for principal=" + principal + " currency=" + currencyCode
        );
        assertEquals(expectedFee.scale(), actualFee.scale());
    }

    @ParameterizedTest(name = "Invalid non-positive principal={0}")
    @ValueSource(strings = {"0", "0.00", "-0.01", "-10000.00"})
    @DisplayName("Rejects zero or negative principal amounts with IllegalArgumentException")
    void shouldRejectNonPositivePrincipalAmounts(String invalidPrincipalStr) {
        BigDecimal invalidPrincipal = new BigDecimal(invalidPrincipalStr);

        IllegalArgumentException ex = assertThrows(
            IllegalArgumentException.class,
            () -> feeCalculator.calculateFee(invalidPrincipal, "EUR")
        );

        assertEquals("principalAmount must be strictly positive", ex.getMessage());
    }

    @Test
    @DisplayName("Rejects null arguments with NullPointerException")
    void shouldRejectNullArguments() {
        NullPointerException nullPrincipalEx = assertThrows(
            NullPointerException.class,
            () -> feeCalculator.calculateFee(null, "EUR")
        );
        assertEquals("principalAmount must not be null", nullPrincipalEx.getMessage());

        NullPointerException nullCurrencyEx = assertThrows(
            NullPointerException.class,
            () -> feeCalculator.calculateFee(new BigDecimal("100.00"), null)
        );
        assertEquals("currencyCode must not be null", nullCurrencyEx.getMessage());
    }
}

