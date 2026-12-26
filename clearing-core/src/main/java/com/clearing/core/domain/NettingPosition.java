package com.clearing.core.domain;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * Immutable representation of a participating financial institution's multilateral
 * net clearing position at the close of a settlement cycle.
 *
 * <p>Calculated deterministically by {@code MultilateralNettingEngine} using the formula:
 * {@code netAmount = totalInbound - totalOutbound}.</p>
 * <ul>
 *   <li>A positive {@code netAmount} indicates the institution is a <b>net receiver</b> (credit due from Central Bank).</li>
 *   <li>A negative {@code netAmount} indicates the institution is a <b>net payer</b> (debit owed to Central Bank).</li>
 *   <li>A zero {@code netAmount} indicates a flat/balanced position requiring no net liquidity transfer.</li>
 * </ul>
 *
 * @param participantBic   ISO 9362 Business Identifier Code of the participating bank
 * @param currency         ISO 4217 three-letter currency code (e.g., "EUR", "BGN")
 * @param totalInbound     Aggregate sum of all cleared incoming credit transfers
 * @param totalOutbound    Aggregate sum of all cleared outgoing credit transfers
 * @param netAmount        Net multilateral settlement position ({@code totalInbound - totalOutbound})
 * @param transactionCount Total number of cleared transactions included in this position
 */
public record NettingPosition(
    String participantBic,
    String currency,
    BigDecimal totalInbound,
    BigDecimal totalOutbound,
    BigDecimal netAmount,
    int transactionCount
) {

    /**
     * Compact canonical constructor enforcing non-null and structural invariants.
     */
    public NettingPosition {
        Objects.requireNonNull(participantBic, "participantBic must not be null");
        Objects.requireNonNull(currency, "currency must not be null");
        Objects.requireNonNull(totalInbound, "totalInbound must not be null");
        Objects.requireNonNull(totalOutbound, "totalOutbound must not be null");
        Objects.requireNonNull(netAmount, "netAmount must not be null");

        if (totalInbound.compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalArgumentException("totalInbound must not be negative");
        }
        if (totalOutbound.compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalArgumentException("totalOutbound must not be negative");
        }
        if (transactionCount < 0) {
            throw new IllegalArgumentException("transactionCount must not be negative");
        }
    }

    /**
     * Indicates whether the participant is owed funds at settlement ({@code netAmount > 0}).
     *
     * @return {@code true} if the institution is a net liquidity receiver
     */
    public boolean isNetReceiver() {
        return netAmount.compareTo(BigDecimal.ZERO) > 0;
    }

    /**
     * Indicates whether the participant owes funds at settlement ({@code netAmount < 0}).
     *
     * @return {@code true} if the institution is a net liquidity payer
     */
    public boolean isNetPayer() {
        return netAmount.compareTo(BigDecimal.ZERO) < 0;
    }

    /**
     * Indicates whether inbound and outbound obligations cancel out completely ({@code netAmount == 0}).
     *
     * @return {@code true} if no net settlement transfer is required
     */
    public boolean isFlat() {
        return netAmount.compareTo(BigDecimal.ZERO) == 0;
    }
}
