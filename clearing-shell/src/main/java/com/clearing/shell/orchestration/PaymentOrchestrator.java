package com.clearing.shell.orchestration;

import com.clearing.core.domain.AccountSnapshot;
import com.clearing.core.domain.AccountSnapshot.AccountStatus;
import com.clearing.core.domain.ClearingDecision;
import com.clearing.core.domain.IsoReasonCode;
import com.clearing.core.domain.PaymentInstruction;
import com.clearing.core.engine.ClearingEngine;
import com.clearing.core.iso20022.Iso20022Pacs002Builder;
import com.clearing.core.statemachine.PaymentStateMachine;
import com.clearing.core.statemachine.PaymentStateMachine.Event;
import com.clearing.core.statemachine.PaymentStateMachine.State;
import com.clearing.core.statemachine.PaymentStateMachine.TransitionResult;
import com.clearing.shell.adapter.out.centralbank.CentralBankSettlementClient;
import com.clearing.shell.adapter.out.centralbank.CentralBankSettlementClient.SettlementGatewayOutcome;
import com.clearing.shell.adapter.out.centralbank.SanctionsGatewayClient;
import com.clearing.shell.adapter.out.persistence.LedgerRepository;
import com.clearing.shell.adapter.out.persistence.OutboxRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class PaymentOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(PaymentOrchestrator.class);
    private static final UUID SYNTHETIC_UNKNOWN_ACCOUNT_ID =
        UUID.fromString("00000000-0000-0000-0000-000000000000");

    private final ClearingEngine clearingEngine;
    private final PaymentStateMachine stateMachine;
    private final Iso20022Pacs002Builder pacs002Builder;
    private final LedgerRepository ledgerRepository;
    private final OutboxRepository outboxRepository;
    private final SanctionsGatewayClient sanctionsGatewayClient;
    private final CentralBankSettlementClient centralBankClient;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final String outboundTopic;

    public PaymentOrchestrator(
            ClearingEngine clearingEngine,
            PaymentStateMachine stateMachine,
            Iso20022Pacs002Builder pacs002Builder,
            LedgerRepository ledgerRepository,
            OutboxRepository outboxRepository,
            SanctionsGatewayClient sanctionsGatewayClient,
            CentralBankSettlementClient centralBankClient,
            TransactionTemplate transactionTemplate,
            Clock clock,
            @Value("${clearing.kafka.topics.outbound:clearing.iso20022.pacs002.outbound}") String outboundTopic) {
        this.clearingEngine = Objects.requireNonNull(clearingEngine, "clearingEngine must not be null");
        this.stateMachine = Objects.requireNonNull(stateMachine, "stateMachine must not be null");
        this.pacs002Builder = Objects.requireNonNull(pacs002Builder, "pacs002Builder must not be null");
        this.ledgerRepository = Objects.requireNonNull(ledgerRepository, "ledgerRepository must not be null");
        this.outboxRepository = Objects.requireNonNull(outboxRepository, "outboxRepository must not be null");
        this.sanctionsGatewayClient = Objects.requireNonNull(sanctionsGatewayClient, "sanctionsGatewayClient must not be null");
        this.centralBankClient = Objects.requireNonNull(centralBankClient, "centralBankClient must not be null");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.outboundTopic = Objects.requireNonNull(outboundTopic, "outboundTopic must not be null");
    }

    public void processInboundPayment(
            PaymentInstruction instruction,
            String rawXml,
            String traceId) {

        Objects.requireNonNull(instruction, "instruction must not be null");
        Objects.requireNonNull(rawXml, "rawXml must not be null");

        Optional<UUID> registeredPaymentId = transactionTemplate.execute(status ->
            ledgerRepository.registerPaymentIfAbsent(instruction, rawXml)
        );

        if (registeredPaymentId == null || registeredPaymentId.isEmpty()) {
            log.info("Duplicate UETR detected; skipping already registered payment [uetr={}]", instruction.uetr());
            return;
        }

        UUID paymentId = registeredPaymentId.get();

        Set<String> sanctionedIbans = sanctionsGatewayClient.fetchSanctionedIbansForInstruction(instruction, traceId);
        AccountSnapshot debtorAccount = ledgerRepository.findAccountByIban(instruction.debtorIban())
            .orElseGet(() -> closedPlaceholderAccount(instruction));

        Instant evaluationTime = Instant.now(clock);

        ClearingDecision decision = clearingEngine.evaluate(
            instruction,
            debtorAccount,
            sanctionedIbans,
            evaluationTime
        );

        switch (decision) {
            case ClearingDecision.Rejected rejected ->
                handlePreClearingRejection(paymentId, instruction, rejected, traceId);

            case ClearingDecision.Approved approved ->
                handleApprovedClearingAndSettlement(paymentId, instruction, debtorAccount, approved, traceId);
        }
    }

    private void handlePreClearingRejection(
            UUID paymentId,
            PaymentInstruction instruction,
            ClearingDecision.Rejected rejected,
            String traceId) {

        Event rejectionEvent = mapReasonToStateMachineEvent(rejected.reasonCode());

        boolean passedAmlFirst = (rejectionEvent != Event.FAIL_AML);
        State amlCheckedState = passedAmlFirst
            ? assertValidTransition(State.INITIATED, Event.PASS_AML)
            : null;
        State priorState = passedAmlFirst ? amlCheckedState : State.INITIATED;
        State terminalState = assertValidTransition(priorState, rejectionEvent);

        Instant reportTime = Instant.now(clock);
        String statusMsgId = generateCompactStatusMessageId();
        String pacs002Xml = pacs002Builder.buildStatusReport(rejected, statusMsgId, reportTime);

        transactionTemplate.executeWithoutResult(status -> {
            long expectedVersion = 0L;
            if (passedAmlFirst) {
                ledgerRepository.transitionPaymentState(
                    paymentId,
                    amlCheckedState,
                    null,
                    null,
                    expectedVersion
                );
                expectedVersion = 1L;
            }
            ledgerRepository.transitionPaymentState(
                paymentId,
                terminalState,
                rejected.reasonCode(),
                null,
                expectedVersion
            );
            enqueuePacs002OutboxEvent(
                paymentId,
                instruction,
                "RJCT",
                rejected.reasonCode() != null ? rejected.reasonCode().name() : null,
                traceId,
                pacs002Xml
            );
        });

        log.info(
            "Payment rejected prior to central bank submission [paymentId={}, uetr={}, reason={}]",
            paymentId,
            instruction.uetr(),
            rejected.reasonCode()
        );
    }

    private void handleApprovedClearingAndSettlement(
            UUID paymentId,
            PaymentInstruction instruction,
            AccountSnapshot debtorAccount,
            ClearingDecision.Approved approved,
            String traceId) {

        State amlCheckedState = assertValidTransition(State.INITIATED, Event.PASS_AML);
        State reservedState = assertValidTransition(amlCheckedState, Event.RESERVE_FUNDS);
        State clearedState = assertValidTransition(reservedState, Event.SUBMIT_CLEARING);

        transactionTemplate.executeWithoutResult(status -> {
            ledgerRepository.transitionPaymentState(
                paymentId,
                amlCheckedState,
                null,
                null,
                0L
            );
            ledgerRepository.reserveFundsAndRecordFee(
                paymentId,
                debtorAccount,
                approved.totalDebitAmount(),
                approved.appliedFee(),
                1L
            );
            ledgerRepository.transitionPaymentState(
                paymentId,
                reservedState,
                null,
                null,
                1L
            );
            ledgerRepository.transitionPaymentState(
                paymentId,
                clearedState,
                null,
                null,
                2L
            );
        });

        SettlementGatewayOutcome gatewayOutcome = Objects.requireNonNull(
            centralBankClient.submitSettlement(instruction, approved.principalAmount(), traceId),
            "centralBankClient.submitSettlement must not return null"
        );

        switch (gatewayOutcome) {
            case SettlementGatewayOutcome.Accepted accepted -> {
                State settledState = assertValidTransition(State.CLEARED, Event.CONFIRM_SETTLEMENT);
                Instant reportTime = accepted.settledAt() != null ? accepted.settledAt() : Instant.now(clock);
                String statusMsgId = generateCompactStatusMessageId();
                String pacs002Xml = pacs002Builder.buildStatusReport(approved, statusMsgId, reportTime);
                transactionTemplate.executeWithoutResult(status -> {
                    ledgerRepository.finalizeSettlement(
                        paymentId,
                        debtorAccount.accountId(),
                        debtorAccount.version(),
                        instruction.creditorIban(),
                        approved.principalAmount(),
                        approved.totalDebitAmount(),
                        approved.currency(),
                        3L
                    );
                    enqueuePacs002OutboxEvent(
                        paymentId,
                        instruction,
                        "ACCP",
                        null,
                        traceId,
                        pacs002Xml
                    );
                });
                log.info(
                    "Payment settled with finality ({}) [paymentId={}, uetr={}, settledAt={}]",
                    settledState,
                    paymentId,
                    instruction.uetr(),
                    accepted.settledAt()
                );
            }
            case SettlementGatewayOutcome.Rejected cbRejected -> {
                State rejectedState = assertValidTransition(State.CLEARED, Event.REJECT_BY_CENTRAL_BANK);
                Instant reportTime = Instant.now(clock);
                ClearingDecision.Rejected finalRejection = new ClearingDecision.Rejected(
                    instruction.messageId(),
                    instruction.uetr(),
                    cbRejected.reasonCode(),
                    cbRejected.reasonDescription(),
                    reportTime
                );
                String statusMsgId = generateCompactStatusMessageId();
                String pacs002Xml = pacs002Builder.buildStatusReport(finalRejection, statusMsgId, reportTime);
                String reasonCodeName = cbRejected.reasonCode() != null ? cbRejected.reasonCode().name() : null;
                transactionTemplate.executeWithoutResult(status -> {
                    ledgerRepository.releaseReservedFundsAndReject(
                        paymentId,
                        debtorAccount.accountId(),
                        debtorAccount.version(),
                        approved.totalDebitAmount(),
                        approved.currency(),
                        cbRejected.reasonCode(),
                        3L
                    );
                    enqueuePacs002OutboxEvent(
                        paymentId,
                        instruction,
                        "RJCT",
                        reasonCodeName,
                        traceId,
                        pacs002Xml
                    );
                });
                log.warn(
                    "Payment rejected by Central Bank ({}) and reserved funds released [paymentId={}, uetr={}, reason={}]",
                    rejectedState,
                    paymentId,
                    instruction.uetr(),
                    cbRejected.reasonCode()
                );
            }
        }
    }

    private State assertValidTransition(State currentState, Event event) {
        TransitionResult result = stateMachine.apply(currentState, event);
        return switch (result) {
            case TransitionResult.Transitioned transitioned -> transitioned.newState();
            case TransitionResult.InvalidTransition invalid ->
                throw new IllegalStateException("State machine invariant violation: " + invalid.errorMessage());
        };
    }

    private Event mapReasonToStateMachineEvent(IsoReasonCode reasonCode) {
        Objects.requireNonNull(reasonCode, "reasonCode must not be null");
        return switch (reasonCode) {
            case RR04 -> Event.FAIL_AML;
            case AM04 -> Event.INSUFFICIENT_FUNDS;
            case AC04, FF01 -> Event.REJECT_BY_CENTRAL_BANK;
        };
    }

    private void enqueuePacs002OutboxEvent(
            UUID paymentId,
            PaymentInstruction instruction,
            String clearingStatus,
            String reasonCode,
            String traceId,
            String pacs002Xml) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-Original-Message-Id", instruction.messageId());
        headers.put("X-UETR", instruction.uetr().toString());
        headers.put("X-Clearing-Status", clearingStatus);
        if (reasonCode != null) {
            headers.put("X-Iso-Reason-Code", reasonCode);
        }
        headers.put("X-Trace-Id", traceId != null ? traceId : "00000000000000000000000000000000");
        String partitionKey = (instruction.debtorIban() != null && !instruction.debtorIban().isBlank())
            ? instruction.debtorIban()
            : instruction.messageId();
        outboxRepository.enqueueEvent(
            paymentId,
            outboundTopic,
            partitionKey,
            headers,
            pacs002Xml
        );
    }

    private AccountSnapshot closedPlaceholderAccount(PaymentInstruction instruction) {
        String iban = (instruction.debtorIban() != null && !instruction.debtorIban().isBlank())
            ? instruction.debtorIban()
            : "UNKNOWN";
        return new AccountSnapshot(
            SYNTHETIC_UNKNOWN_ACCOUNT_ID,
            iban,
            instruction.debtorBic(),
            instruction.currency(),
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            AccountStatus.CLOSED,
            0L
        );
    }

    private String generateCompactStatusMessageId() {
        String compactUuid = UUID.randomUUID().toString().replace("-", "");
        return "STS-" + compactUuid.substring(0, 31);
    }
}

