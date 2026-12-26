package com.clearing.core.domain;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable point-in-time projection of a participating institution's settlement account.
 *
 * <p>Fetched by the Imperative Shell from PostgreSQL and passed into the Functional Core
 * as pure data so liquidity and account-status rules can be evaluated deterministically
 * without database I/O or mocks.</p>
 *
 * @param accountId        Unique internal identifier of the participant account
 * @param iban             ISO 13616 International Bank Account Number
 * @param bic              ISO 9362 Business Identifier Code of the owning institution
 * @param currency         ISO 4217 three-letter currency code (e.g., "EUR", "BGN")
 * @param availableBalance Unencumbered liquidity available for immediate reservation
 * @param reservedBalance  Liquidity currently ring-fenced for in-flight clearing instructions
 * @param status           Operational lifecycle status of the account ({@code ACTIVE}, {@code CLOSED}, {@code FROZEN})
 * @param version          Optimistic locking version counter for safe persistence updates
 */
public record AccountSnapshot(
    UUID accountId,
    String iban,
    String bic,
    String currency,
    BigDecimal availableBalance,
    BigDecimal reservedBalance,
    AccountStatus status,
    long version
) {

    /**
     * Operational status of a participant settlement account.
     */
    public enum AccountStatus {
        ACTIVE,
        CLOSED,
        FROZEN
    }

    /**
     * Compact canonical constructor enforcing non-null invariants on account attributes.
     */
    public AccountSnapshot {
        Objects.requireNonNull(accountId, "accountId must not be null");
        Objects.requireNonNull(iban, "iban must not be null");
        Objects.requireNonNull(bic, "bic must not be null");
        Objects.requireNonNull(currency, "currency must not be null");
        Objects.requireNonNull(availableBalance, "availableBalance must not be null");
        Objects.requireNonNull(reservedBalance, "reservedBalance must not be null");
        Objects.requireNonNull(status, "status must not be null");
    }

    /**
     * Convenience predicate indicating whether the account is eligible to initiate
     * or receive interbank clearing instructions.
     *
     * @return {@code true} if and only if the account status is {@link AccountStatus#ACTIVE}
     */
    public boolean isActive() {
        return status == AccountStatus.ACTIVE;
    }
}
