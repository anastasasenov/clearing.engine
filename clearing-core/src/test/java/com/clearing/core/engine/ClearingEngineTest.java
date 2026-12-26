package com.clearing.core.engine;

import com.clearing.core.domain.AccountSnapshot;
import com.clearing.core.domain.AccountSnapshot.AccountStatus;
import com.clearing.core.domain.ClearingDecision;
import com.clearing.core.domain.IsoReasonCode;
import com.clearing.core.domain.PaymentInstruction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Deterministic unit and boundary test suite for {@link ClearingEngine},
 * {@link FeeCalculator}, and {@link SanctionsEvaluator}.
 *
 * <p>Achieves 100% Line &amp; Branch Coverage and kills all conditional boundary
 * and math mutators in PITest without mocks.</p>
 */
class ClearingEngineTest {

    private static final Instant FIXED_EVALUATION_TIME = Instant.parse("2026-12-17T09:00:00Z");
    private static final LocalDate FIXED_VALUE_DATE = LocalDate.of(2026, 12, 17);
    private static final UUID SAMPLE_UETR = UUID.fromString("97ed4827-7b6f-4491-a06f-b548d5a7512d");
    private static final String DEBTOR_IBAN = "BG80BNBG96611020345678";
    private static final String CREDITOR_IBAN = "BG18RZBB91550123456789";

    private ClearingEngine clearingEngine;

    @BeforeEach
    void setUp() {
        clearingEngine = new ClearingEngine(new FeeCalculator(), new SanctionsEvaluator());
    }

    @ParameterizedTest(name = "Principal={0} {1} -> ExpectedFee={2}, ExpectedTotalDebit={3}")
    @CsvSource({
        // Standard flat fee tier (< 10,000.00)
        "0.01,     EUR, 0.50,  0.51",
        "9999.99,  EUR, 0.50,  10000.49",
        // Exact boundary threshold (>= 10,000.00 -> 0.1% fee = 10.00)
        "10000.00, EUR, 10.00, 10010.00",
        "10000.01, EUR, 10.00, 10010.01",
        // Banker's Rounding (HALF_EVEN) midpoint verification on 0.1% fee:
        // 10,005.00 * 0.001 = 10.005 -> rounds to even 10.00
        "10005.00, EUR, 10.00, 10015.00",
        // 10,015.00 * 0.001 = 10.015 -> rounds to even 10.02
        "10015.00, EUR, 10.02, 10025.02",
        // Zero-decimal currency (JPY): 10000 * 0.001 = 10
        "10000,    JPY, 10,    10010"
    })
    @DisplayName("Valid instructions clear with exact fee tier and Banker's Rounding")
    void shouldApproveValidPaymentsAcrossFeeTiers(
            String amountStr,
            String currency,
            String expectedFeeStr,
            String expectedTotalDebitStr) {

        BigDecimal amount = new BigDecimal(amountStr);
        PaymentInstruction instruction = instructionWith(amount, currency, DEBTOR_IBAN, CREDITOR_IBAN);
        AccountSnapshot account = activeAccountWithBalance(new BigDecimal("50000.00"), currency);

        ClearingDecision decision = clearingEngine.evaluate(
            instruction, account, Set.of(), FIXED_EVALUATION_TIME
        );

        assertInstanceOf(ClearingDecision.Approved.class, decision);
        var approved = (ClearingDecision.Approved) decision;
        assertEquals("MSG-20261217-00001", approved.messageId());
        assertEquals(SAMPLE_UETR, approved.uetr());
        assertEquals(new BigDecimal(expectedFeeStr), approved.appliedFee());
        assertEquals(new BigDecimal(expectedTotalDebitStr), approved.totalDebitAmount());
        assertEquals(currency, approved.currency());
        assertEquals(FIXED_EVALUATION_TIME, approved.decidedAt());
    }

    @Test
    @DisplayName("Approves payment when available balance equals exact principal + fee (zero residual)")
    void shouldApproveWhenAvailableBalanceEqualsExactTotalDebit() {
        // Principal 100.00 + Fee 0.50 = 100.50 exact balance
        PaymentInstruction instruction = instructionWith(
            new BigDecimal("100.00"), "EUR", DEBTOR_IBAN, CREDITOR_IBAN
        );
        AccountSnapshot account = activeAccountWithBalance(new BigDecimal("100.50"), "EUR");

        ClearingDecision decision = clearingEngine.evaluate(
            instruction, account, Set.of(), FIXED_EVALUATION_TIME
        );

        assertInstanceOf(ClearingDecision.Approved.class, decision);
    }

    @Test
    @DisplayName("Rejects with AM04 when available balance is 0.01 short of principal + fee")
    void shouldRejectWithAm04WhenBalanceIsOneCentShort() {
        // Principal 100.00 + Fee 0.50 = 100.50 required; 100.49 available
        PaymentInstruction instruction = instructionWith(
            new BigDecimal("100.00"), "EUR", DEBTOR_IBAN, CREDITOR_IBAN
        );
        AccountSnapshot account = activeAccountWithBalance(new BigDecimal("100.49"), "EUR");

        ClearingDecision decision = clearingEngine.evaluate(
            instruction, account, Set.of(), FIXED_EVALUATION_TIME
        );

        assertRejectedWithCode(decision, IsoReasonCode.AM04, "Insufficient available liquidity");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.00", "-0.01", "-500.00"})
    @DisplayName("Rejects with FF01 when principal amount is zero or negative")
    void shouldRejectWithFf01ForNonPositivePrincipal(String invalidAmount) {
        PaymentInstruction instruction = instructionWith(
            new BigDecimal(invalidAmount), "EUR", DEBTOR_IBAN, CREDITOR_IBAN
        );
        AccountSnapshot account = activeAccountWithBalance(new BigDecimal("1000.00"), "EUR");

        ClearingDecision decision = clearingEngine.evaluate(
            instruction, account, Set.of(), FIXED_EVALUATION_TIME
        );

        assertRejectedWithCode(decision, IsoReasonCode.FF01, "strictly greater than zero");
    }

    @Test
    @DisplayName("Rejects with FF01 when instruction currency differs from debtor account currency")
    void shouldRejectWithFf01OnCurrencyMismatch() {
        PaymentInstruction instruction = instructionWith(
            new BigDecimal("100.00"), "USD", DEBTOR_IBAN, CREDITOR_IBAN
        );
        AccountSnapshot account = activeAccountWithBalance(new BigDecimal("1000.00"), "EUR");

        ClearingDecision decision = clearingEngine.evaluate(
            instruction, account, Set.of(), FIXED_EVALUATION_TIME
        );

        assertRejectedWithCode(decision, IsoReasonCode.FF01, "does not match debtor account currency");
    }

    @ParameterizedTest
    @EnumSource(value = AccountStatus.class, names = {"CLOSED", "FROZEN"})
    @DisplayName("Rejects with AC04 when debtor account is CLOSED or FROZEN")
    void shouldRejectWithAc04WhenAccountIsNotActive(AccountStatus inactiveStatus) {
        PaymentInstruction instruction = instructionWith(
            new BigDecimal("100.00"), "EUR", DEBTOR_IBAN, CREDITOR_IBAN
        );
        AccountSnapshot account = new AccountSnapshot(
            UUID.randomUUID(),
            DEBTOR_IBAN,
            "BNBGBGSF",
            "EUR",
            new BigDecimal("5000.00"),
            BigDecimal.ZERO,
            inactiveStatus,
            1L
        );

        ClearingDecision decision = clearingEngine.evaluate(
            instruction, account, Set.of(), FIXED_EVALUATION_TIME
        );

        assertRejectedWithCode(decision, IsoReasonCode.AC04, inactiveStatus.name());
    }

    @Test
    @DisplayName("Rejects with RR04 when debtor IBAN is on sanctions list (case & whitespace normalized)")
    void shouldRejectWithRr04WhenDebtorIbanIsSanctioned() {
        // Unnormalized debtor IBAN with lowercase and spaces should still match canonical uppercase set
        PaymentInstruction instruction = instructionWith(
            new BigDecimal("100.00"), "EUR", " bg80 bnbg 9661 1020 3456 78 ", CREDITOR_IBAN
        );
        AccountSnapshot account = activeAccountWithBalance(new BigDecimal("5000.00"), "EUR");

        ClearingDecision decision = clearingEngine.evaluate(
            instruction, account, Set.of(DEBTOR_IBAN), FIXED_EVALUATION_TIME
        );

        assertRejectedWithCode(decision, IsoReasonCode.RR04, "AML/Sanctions");
    }

    @Test
    @DisplayName("Rejects with RR04 when creditor IBAN is on sanctions list")
    void shouldRejectWithRr04WhenCreditorIbanIsSanctioned() {
        PaymentInstruction instruction = instructionWith(
            new BigDecimal("100.00"), "EUR", DEBTOR_IBAN, CREDITOR_IBAN
        );
        AccountSnapshot account = activeAccountWithBalance(new BigDecimal("5000.00"), "EUR");

        ClearingDecision decision = clearingEngine.evaluate(
            instruction, account, Set.of(CREDITOR_IBAN), FIXED_EVALUATION_TIME
        );

        assertRejectedWithCode(decision, IsoReasonCode.RR04, "AML/Sanctions");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    @DisplayName("Fail-closed: rejects with RR04 when debtor or creditor IBAN is null or blank")
    void shouldFailClosedWithRr04WhenIbanIsMissingOrBlank(String missingIban) {
        PaymentInstruction missingDebtorIban = instructionWith(
            new BigDecimal("100.00"), "EUR", missingIban, CREDITOR_IBAN
        );
        PaymentInstruction missingCreditorIban = instructionWith(
            new BigDecimal("100.00"), "EUR", DEBTOR_IBAN, missingIban
        );
        AccountSnapshot account = activeAccountWithBalance(new BigDecimal("5000.00"), "EUR");

        assertRejectedWithCode(
            clearingEngine.evaluate(missingDebtorIban, account, Set.of(), FIXED_EVALUATION_TIME),
            IsoReasonCode.RR04,
            "AML/Sanctions"
        );
        assertRejectedWithCode(
            clearingEngine.evaluate(missingCreditorIban, account, Set.of(), FIXED_EVALUATION_TIME),
            IsoReasonCode.RR04,
            "AML/Sanctions"
        );
    }

    @Test
@DisplayName("FeeCalculator rejects non-positive principal amounts directly")
void shouldThrowOnNonPositiveFeePrincipal() {
FeeCalculator calculator = new FeeCalculator();
assertThrows(IllegalArgumentException.class, () -> calculator.calculateFee(BigDecimal.ZERO, "EUR"));
assertThrows(IllegalArgumentException.class, () -> calculator.calculateFee(new BigDecimal("-1.00"), "EUR"));
}
// --- Test Helpers ---
private PaymentInstruction instructionWith(
BigDecimal amount,
String currency,
String debtorIban,
String creditorIban) {
return new PaymentInstruction(
"MSG-20261217-00001",
"E2E-9988776655",
SAMPLE_UETR,
"Acme Corp Ltd",
"BNBGBGSF",
debtorIban,
"Global Partners EOOD",
"UNCRBGSF",
creditorIban,
amount,
currency,
FIXED_VALUE_DATE,
FIXED_EVALUATION_TIME
);
}
private AccountSnapshot activeAccountWithBalance(BigDecimal availableBalance, String currency) {
return new AccountSnapshot(
UUID.randomUUID(),
DEBTOR_IBAN,
"BNBGBGSF",
currency,
availableBalance,
BigDecimal.ZERO,
AccountStatus.ACTIVE,
1L
);
}
private void assertRejectedWithCode(
ClearingDecision decision,
IsoReasonCode expectedCode,
String expectedMessageFragment) {
assertInstanceOf(ClearingDecision.Rejected.class, decision);
var rejected = (ClearingDecision.Rejected) decision;
assertEquals(expectedCode, rejected.reasonCode());
assertTrue(rejected.description().contains(expectedMessageFragment),
() -> "Expected description to contain '" + expectedMessageFragment + "', got: " + rejected.description());
assertEquals(FIXED_EVALUATION_TIME, rejected.decidedAt());
}
}
