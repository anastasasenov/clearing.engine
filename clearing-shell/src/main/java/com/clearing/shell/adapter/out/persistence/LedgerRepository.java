package com.clearing.shell.adapter.out.persistence;

import com.clearing.core.domain.AccountSnapshot;
import com.clearing.core.domain.AccountSnapshot.AccountStatus;
import com.clearing.core.domain.IsoReasonCode;
import com.clearing.core.domain.PaymentInstruction;
import com.clearing.core.statemachine.PaymentStateMachine.State;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Outgoing PostgreSQL persistence adapter managing the append-only clearing ledger,
 * participant account balances, and idempotent payment state records.
 *
 * <p>Enforces institutional data-integrity invariants defined in
 * {@code V1__init_clearing_ledger.sql}:
 * <ul>
 *   <li><b>Idempotent Registration:</b> Duplicate {@code UETR} or {@code (message_id, end_to_end_id)}
 *       deliveries are safely ignored via {@code ON CONFLICT DO NOTHING}.</li>
 *   <li><b>Optimistic Locking:</b> Every balance and payment state mutation checks the expected
 *       {@code version} counter and throws {@link OptimisticLockingFailureException} on race conflicts.</li>
 *   <li><b>Append-Only Audit Trail:</b> All balance movements are recorded as immutable rows
 *       in {@code ledger_entries} protected by a database-level {@code BEFORE UPDATE OR DELETE} trigger.</li>
 * </ul>
 */
@Repository
public class LedgerRepository {

    private final JdbcClient jdbcClient;

    public LedgerRepository(JdbcClient jdbcClient) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
    }

    /**
     * Atomically registers an inbound {@link PaymentInstruction} in {@code INITIATED} state
     * if its {@code UETR} has not been processed previously.
     *
     * @param instruction normalized ISO 20022 payment instruction
     * @param rawXml      original validated {@code pacs.008} XML payload
     * @return generated {@code payment_id} if newly inserted, or {@link Optional#empty()} if duplicate
     */
    public Optional<UUID> registerPaymentIfAbsent(PaymentInstruction instruction, String rawXml) {
        Objects.requireNonNull(instruction, "instruction must not be null");
        Objects.requireNonNull(rawXml, "rawXml must not be null");

        return jdbcClient.sql("""
            INSERT INTO payment_instructions (
                message_id,
                end_to_end_id,
                uetr,
                debtor_iban,
                creditor_iban,
                principal_amount,
                currency,
                current_state,
                raw_pacs008_xml
            )
            VALUES (
                :messageId,
                :endToEndId,
                :uetr,
                :debtorIban,
                :creditorIban,
                :principalAmount,
                :currency,
                'INITIATED',
                XMLPARSE(DOCUMENT CAST(:rawXml AS TEXT))
            )
            ON CONFLICT DO NOTHING
            RETURNING payment_id
            """)
            .param("messageId", instruction.messageId())
            .param("endToEndId", instruction.endToEndId())
            .param("uetr", instruction.uetr())
            .param("debtorIban", instruction.debtorIban())
            .param("creditorIban", instruction.creditorIban())
            .param("principalAmount", instruction.amount())
            .param("currency", instruction.currency())
            .param("rawXml", rawXml)
            .query(UUID.class)
            .optional();
    }

    /**
     * Fetches a point-in-time {@link AccountSnapshot} by IBAN to pass into the Functional Core.
     *
     * @param iban ISO 13616 International Bank Account Number
     * @return immutable account projection if found
     */
    public Optional<AccountSnapshot> findAccountByIban(String iban) {
        if (iban == null || iban.isBlank()) {
            return Optional.empty();
        }

        return jdbcClient.sql("""
            SELECT account_id,
                   iban,
                   bic,
                   currency,
                   available_balance,
                   reserved_balance,
                   status,
                   version
              FROM participant_accounts
             WHERE iban = :iban
            """)
            .param("iban", iban)
            .query(this::mapAccountSnapshot)
            .optional();
    }

    /**
     * Ring-fences liquidity ({@code principal + fee}) from {@code available_balance} into
     * {@code reserved_balance} using optimistic locking and appends an immutable
     * {@code RESERVE} entry to {@code ledger_entries}.
     *
     * @param paymentId              internal payment UUID
     * @param account                point-in-time debtor account snapshot
     * @param totalDebit             total liquidity to reserve ({@code principal + appliedFee})
     * @param appliedFee             calculated clearing fee to persist on the payment record
     * @param expectedPaymentVersion current optimistic lock version of {@code payment_instructions}
     * @throws OptimisticLockingFailureException if concurrent updates occur or liquidity is insufficient
     */
    @Transactional
    public void reserveFundsAndRecordFee(
            UUID paymentId,
            AccountSnapshot account,
            BigDecimal totalDebit,
            BigDecimal appliedFee,
            long expectedPaymentVersion) {
        Objects.requireNonNull(paymentId, "paymentId must not be null");
        Objects.requireNonNull(account, "account must not be null");
        Objects.requireNonNull(totalDebit, "totalDebit must not be null");

        BigDecimal newAvailableBalance = jdbcClient.sql("""
            UPDATE participant_accounts
               SET available_balance = available_balance - :totalDebit,
                   reserved_balance  = reserved_balance + :totalDebit,
                   version           = version + 1,
                   updated_at        = NOW()
             WHERE account_id = :accountId
               AND version = :expectedVersion
               AND status = 'ACTIVE'
               AND available_balance >= :totalDebit
            RETURNING available_balance
            """)
            .param("totalDebit", totalDebit)
            .param("accountId", account.accountId())
            .param("expectedVersion", account.version())
            .query(BigDecimal.class)
            .optional()
            .orElseThrow(() -> new OptimisticLockingFailureException(
                "Optimistic lock or liquidity conflict reserving funds on account: " + account.accountId()
            ));

        appendLedgerEntry(
            UUID.randomUUID(),
            paymentId,
            account.accountId(),
            "RESERVE",
            totalDebit,
            account.currency(),
            newAvailableBalance
        );

        transitionPaymentState(paymentId, State.FUNDS_RESERVED, null, appliedFee, expectedPaymentVersion);
    }

    /**
     * Finalizes settlement in the append-only ledger: consumes reserved debtor funds
     * ({@code DEBIT}), credits the beneficiary account ({@code CREDIT}) if held locally,
     * and transitions the payment to {@link State#SETTLED}.
     *
     * @param paymentId              internal payment UUID
     * @param debtorAccountId        debtor account UUID
     * @param expectedDebtorVersion  expected optimistic lock version on debtor account
     * @param creditorIban           beneficiary IBAN
     * @param principalAmount        net interbank settlement principal
     * @param totalDebit             total reserved amount ({@code principal + fee})
     * @param currency               ISO 4217 currency code
     * @param expectedPaymentVersion current optimistic lock version of {@code payment_instructions}
     */
    @Transactional
    public void finalizeSettlement(
            UUID paymentId,
            UUID debtorAccountId,
            long expectedDebtorVersion,
            String creditorIban,
            BigDecimal principalAmount,
            BigDecimal totalDebit,
            String currency,
            long expectedPaymentVersion) {
        Objects.requireNonNull(paymentId, "paymentId must not be null");
        Objects.requireNonNull(debtorAccountId, "debtorAccountId must not be null");
        Objects.requireNonNull(principalAmount, "principalAmount must not be null");
        Objects.requireNonNull(totalDebit, "totalDebit must not be null");
        Objects.requireNonNull(currency, "currency must not be null");

        UUID txGroupId = UUID.randomUUID();

        // 1. Consume reserved funds and record final DEBIT on debtor account
        BigDecimal remainingReservedBalance = jdbcClient.sql("""
            UPDATE participant_accounts
               SET reserved_balance = reserved_balance - :totalDebit,
                   version          = version + 1,
                   updated_at       = NOW()
             WHERE account_id = :accountId
               AND version = :expectedVersion
               AND reserved_balance >= :totalDebit
            RETURNING reserved_balance
            """)
            .param("totalDebit", totalDebit)
            .param("accountId", debtorAccountId)
            .param("expectedVersion", expectedDebtorVersion)
            .query(BigDecimal.class)
            .optional()
            .orElseThrow(() -> new OptimisticLockingFailureException(
                "Optimistic lock or reserved balance conflict on debtor account: " + debtorAccountId
            ));

        appendLedgerEntry(
            txGroupId,
            paymentId,
            debtorAccountId,
            "DEBIT",
            totalDebit,
            currency,
            remainingReservedBalance
        );

        // 2. Credit beneficiary account if managed within this clearing participant ledger
        findAccountByIban(creditorIban).ifPresent(creditor -> {
            BigDecimal creditorPostBalance = jdbcClient.sql("""
                UPDATE participant_accounts
                   SET available_balance = available_balance + :principalAmount,
                       version           = version + 1,
                       updated_at        = NOW()
                 WHERE account_id = :accountId
                   AND version = :expectedVersion
                   AND status = 'ACTIVE'
                RETURNING available_balance
                """)
                .param("principalAmount", principalAmount)
                .param("accountId", creditor.accountId())
                .param("expectedVersion", creditor.version())
                .query(BigDecimal.class)
                .optional()
                .orElseThrow(() -> new OptimisticLockingFailureException(
                    "Optimistic lock or status conflict crediting beneficiary account: " + creditor.accountId()
                ));

            appendLedgerEntry(
                txGroupId,
                paymentId,
                creditor.accountId(),
                "CREDIT",
                principalAmount,
                currency,
                creditorPostBalance
            );
        });

        // 3. Transition payment instruction to immutable terminal SETTLED state
        transitionPaymentState(paymentId, State.SETTLED, null, null, expectedPaymentVersion);
    }

    /**
     * Releases previously reserved funds back to {@code available_balance} and transitions
     * the payment to {@link State#REJECTED} if the Central Bank rejects settlement post-reservation.
     *
     * @param paymentId              internal payment UUID
     * @param debtorAccountId        debtor account UUID
     * @param expectedDebtorVersion  expected optimistic lock version on debtor account
     * @param totalDebit             reserved liquidity to release
     * @param currency               ISO 4217 currency code
     * @param reasonCode             standardized ISO 20022 rejection code
     * @param expectedPaymentVersion current optimistic lock version of {@code payment_instructions}
     */
    @Transactional
    public void releaseReservedFundsAndReject(
            UUID paymentId,
            UUID debtorAccountId,
            long expectedDebtorVersion,
            BigDecimal totalDebit,
            String currency,
            IsoReasonCode reasonCode,
            long expectedPaymentVersion) {
        Objects.requireNonNull(paymentId, "paymentId must not be null");
        Objects.requireNonNull(debtorAccountId, "debtorAccountId must not be null");
        Objects.requireNonNull(totalDebit, "totalDebit must not be null");
        Objects.requireNonNull(currency, "currency must not be null");
        Objects.requireNonNull(reasonCode, "reasonCode must not be null");

        BigDecimal restoredAvailableBalance = jdbcClient.sql("""
            UPDATE participant_accounts
               SET reserved_balance  = reserved_balance - :totalDebit,
                   available_balance = available_balance + :totalDebit,
                   version           = version + 1,
                   updated_at        = NOW()
             WHERE account_id = :accountId
               AND version = :expectedVersion
               AND reserved_balance >= :totalDebit
            RETURNING available_balance
            """)
            .param("totalDebit", totalDebit)
            .param("accountId", debtorAccountId)
            .param("expectedVersion", expectedDebtorVersion)
            .query(BigDecimal.class)
            .optional()
            .orElseThrow(() -> new OptimisticLockingFailureException(
                "Optimistic lock or reserved balance conflict releasing funds on account: " + debtorAccountId
            ));

        appendLedgerEntry(
            UUID.randomUUID(),
            paymentId,
            debtorAccountId,
            "RELEASE",
            totalDebit,
            currency,
            restoredAvailableBalance
        );

        transitionPaymentState(paymentId, State.REJECTED, reasonCode, null, expectedPaymentVersion);
    }

    /**
     * Updates the lifecycle state of a payment instruction using optimistic version locking.
     *
     * @param paymentId       internal payment UUID
     * @param targetState     validated next state from {@code PaymentStateMachine}
     * @param reasonCode      optional ISO 20022 rejection reason code (required when {@code REJECTED})
     * @param feeAmount       optional calculated clearing fee to persist
     * @param expectedVersion expected {@code version} counter on {@code payment_instructions}
     */
    @Transactional
    public void transitionPaymentState(
            UUID paymentId,
            State targetState,
            IsoReasonCode reasonCode,
            BigDecimal feeAmount,
            long expectedVersion) {
        Objects.requireNonNull(paymentId, "paymentId must not be null");
        Objects.requireNonNull(targetState, "targetState must not be null");

        int updatedRows = jdbcClient.sql("""
            UPDATE payment_instructions
               SET current_state   = :targetState,
                   iso_reason_code = COALESCE(CAST(:reasonCode AS VARCHAR), iso_reason_code),
                   fee_amount      = COALESCE(CAST(:feeAmount AS NUMERIC), fee_amount),
                   version         = version + 1,
                   updated_at      = NOW()
             WHERE payment_id = :paymentId
               AND version = :expectedVersion
            """)
            .param("targetState", targetState.name())
            .param("reasonCode", reasonCode != null ? reasonCode.name() : null)
            .param("feeAmount", feeAmount)
            .param("paymentId", paymentId)
            .param("expectedVersion", expectedVersion)
            .update();

        if (updatedRows == 0) {
            throw new OptimisticLockingFailureException(
                "Optimistic lock conflict transitioning payment " + paymentId + " to state " + targetState
            );
        }
    }

    private void appendLedgerEntry(
            UUID transactionGroupId,
            UUID paymentId,
            UUID accountId,
            String entryType,
            BigDecimal amount,
            String currency,
            BigDecimal balanceAfter) {
        jdbcClient.sql("""
            INSERT INTO ledger_entries (
                transaction_group_id,
                payment_id,
                account_id,
                entry_type,
                amount,
                currency,
                balance_after
            )
            VALUES (
                :txGroupId,
                :paymentId,
                :accountId,
                :entryType,
                :amount,
                :currency,
                :balanceAfter
            )
            """)
            .param("txGroupId", transactionGroupId)
            .param("paymentId", paymentId)
            .param("accountId", accountId)
            .param("entryType", entryType)
            .param("amount", amount)
            .param("currency", currency)
            .param("balanceAfter", balanceAfter)
            .update();
    }

    private AccountSnapshot mapAccountSnapshot(ResultSet rs, int rowNum) throws SQLException {
        return new AccountSnapshot(
            rs.getObject("account_id", UUID.class),
            rs.getString("iban"),
            rs.getString("bic"),
            rs.getString("currency"),
            rs.getBigDecimal("available_balance"),
            rs.getBigDecimal("reserved_balance"),
            AccountStatus.valueOf(rs.getString("status")),
            rs.getLong("version")
        );
    }
}

