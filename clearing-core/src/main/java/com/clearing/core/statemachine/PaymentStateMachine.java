package com.clearing.core.statemachine;

import com.clearing.core.domain.IsoReasonCode;

import java.util.Objects;

/**
 * Pure, deterministic finite state machine governing the lifecycle of an interbank
 * payment instruction inside the Functional Core.
 *
 * <p>Evaluates state transitions as a total mathematical function:
 * {@code (State, Event) -> TransitionResult}.</p>
 *
 * <p>Key safety guarantees:
 * <ul>
 *   <li><b>Compile-Time Exhaustiveness:</b> Uses Java 21 {@code switch} expressions over all
 *       {@link State} enum constants so no state can ever be silently omitted.</li>
 *   <li><b>Immutable Terminal States:</b> Once a payment reaches {@link State#SETTLED} or
 *       {@link State#REJECTED}, all subsequent events return {@link TransitionResult.InvalidTransition},
 *       preventing race conditions or duplicate state mutations from out-of-order Kafka deliveries.</li>
 *   <li><b>100% Matrix Verifiability:</b> Designed for exhaustive Cartesian product testing across
 *       all {@code State.values() x Event.values()} pairs (6 x 7 = 42 combinations).</li>
 * </ul>
 */
public final class PaymentStateMachine {

    /**
     * Lifecycle states of an interbank payment instruction.
     */
    public enum State {
        INITIATED,
        AML_CHECKED,
        FUNDS_RESERVED,
        CLEARED,
        SETTLED,   // Terminal state (Finality achieved)
        REJECTED   // Terminal state (Final rejection)
    }

    /**
     * Domain events driving payment lifecycle transitions.
     */
    public enum Event {
        PASS_AML,
        FAIL_AML,
        RESERVE_FUNDS,
        INSUFFICIENT_FUNDS,
        SUBMIT_CLEARING,
        CONFIRM_SETTLEMENT,
        REJECT_BY_CENTRAL_BANK
    }

    /**
     * Exhaustive algebraic outcome of a state transition attempt.
     */
    public sealed interface TransitionResult permits
        TransitionResult.Transitioned,
        TransitionResult.InvalidTransition {

        /**
         * Represents a valid state transition.
         *
         * @param previousState state prior to applying the event
         * @param newState      resulting state after applying the event
         * @param reasonCode    ISO 20022 rejection reason code when transitioning to {@link State#REJECTED};
         *                      {@code null} for non-rejection transitions
         */
        record Transitioned(
            State previousState,
            State newState,
            IsoReasonCode reasonCode
        ) implements TransitionResult {

            public Transitioned {
                Objects.requireNonNull(previousState, "previousState must not be null");
                Objects.requireNonNull(newState, "newState must not be null");
            }
        }

        /**
         * Represents a forbidden state transition rejected by the state machine rules.
         *
         * @param currentState   unchanged state of the payment instruction
         * @param attemptedEvent event that was rejected
         * @param errorMessage   diagnostic message explaining the invalid transition
         */
        record InvalidTransition(
            State currentState,
            Event attemptedEvent,
            String errorMessage
        ) implements TransitionResult {

            public InvalidTransition {
                Objects.requireNonNull(currentState, "currentState must not be null");
                Objects.requireNonNull(attemptedEvent, "attemptedEvent must not be null");
                Objects.requireNonNull(errorMessage, "errorMessage must not be null");
            }
        }
    }

    /**
     * Applies a lifecycle {@link Event} to the given {@link State} deterministically.
     *
     * @param currentState current lifecycle state of the payment instruction
     * @param event        lifecycle event to apply
     * @return {@link TransitionResult.Transitioned} if the transition is permitted, or
     *         {@link TransitionResult.InvalidTransition} if the transition violates lifecycle rules
     * @throws NullPointerException if {@code currentState} or {@code event} is null
     */
    public TransitionResult apply(State currentState, Event event) {
        Objects.requireNonNull(currentState, "currentState must not be null");
        Objects.requireNonNull(event, "event must not be null");

        return switch (currentState) {
            case INITIATED -> switch (event) {
                case PASS_AML -> new TransitionResult.Transitioned(
                    currentState, State.AML_CHECKED, null
                );
                case FAIL_AML -> new TransitionResult.Transitioned(
                    currentState, State.REJECTED, IsoReasonCode.RR04
                );
                default -> invalid(currentState, event);
            };
            case AML_CHECKED -> switch (event) {
                case RESERVE_FUNDS -> new TransitionResult.Transitioned(
                    currentState, State.FUNDS_RESERVED, null
                );
                case INSUFFICIENT_FUNDS -> new TransitionResult.Transitioned(
                    currentState, State.REJECTED, IsoReasonCode.AM04
                );
                default -> invalid(currentState, event);
            };
            case FUNDS_RESERVED -> switch (event) {
                case SUBMIT_CLEARING -> new TransitionResult.Transitioned(
                    currentState, State.CLEARED, null
                );
                case REJECT_BY_CENTRAL_BANK -> new TransitionResult.Transitioned(
                    currentState, State.REJECTED, IsoReasonCode.AC04
                );
                default -> invalid(currentState, event);
            };
            case CLEARED -> switch (event) {
                case CONFIRM_SETTLEMENT -> new TransitionResult.Transitioned(
                    currentState, State.SETTLED, null
                );
                case REJECT_BY_CENTRAL_BANK -> new TransitionResult.Transitioned(
                    currentState, State.REJECTED, IsoReasonCode.AC04
                );
                default -> invalid(currentState, event);
            };
            // Terminal states are strictly immutable
            case SETTLED, REJECTED -> invalid(currentState, event);
        };
    }

    private TransitionResult.InvalidTransition invalid(State state, Event event) {
        return new TransitionResult.InvalidTransition(
            state,
            event,
            "Transition not allowed from state " + state + " on event " + event
        );
    }
}
