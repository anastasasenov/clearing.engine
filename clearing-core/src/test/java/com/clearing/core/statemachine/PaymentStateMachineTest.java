package com.clearing.core.statemachine;

import com.clearing.core.domain.IsoReasonCode;
import com.clearing.core.statemachine.PaymentStateMachine.Event;
import com.clearing.core.statemachine.PaymentStateMachine.State;
import com.clearing.core.statemachine.PaymentStateMachine.TransitionResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Arrays;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exhaustive Cartesian-product test suite for {@link PaymentStateMachine}.
 *
 * <p>Dynamically generates all {@code State.values() x Event.values()} combinations
 * (6 states x 7 events = 42 pairs) and verifies that:
 * <ul>
 *   <li>Exactly 8 permitted transitions produce {@link TransitionResult.Transitioned}
 *       with the expected target {@link State} and {@link IsoReasonCode}.</li>
 *   <li>All 34 forbidden transitions (including any event applied to terminal states
 *       {@link State#SETTLED} or {@link State#REJECTED}) return {@link TransitionResult.InvalidTransition}.</li>
 * </ul>
 */
class PaymentStateMachineTest {

    private PaymentStateMachine stateMachine;

    private record TransitionKey(State state, Event event) {}
    private record ExpectedOutcome(State nextState, IsoReasonCode reasonCode) {}

    /**
     * Authoritative definition of the 8 permitted lifecycle transitions.
     */
    private static final Map<TransitionKey, ExpectedOutcome> ALLOWED_TRANSITIONS = Map.of(
        new TransitionKey(State.INITIATED, Event.PASS_AML),
            new ExpectedOutcome(State.AML_CHECKED, null),
        new TransitionKey(State.INITIATED, Event.FAIL_AML),
            new ExpectedOutcome(State.REJECTED, IsoReasonCode.RR04),
        new TransitionKey(State.AML_CHECKED, Event.RESERVE_FUNDS),
            new ExpectedOutcome(State.FUNDS_RESERVED, null),
        new TransitionKey(State.AML_CHECKED, Event.INSUFFICIENT_FUNDS),
            new ExpectedOutcome(State.REJECTED, IsoReasonCode.AM04),
        new TransitionKey(State.FUNDS_RESERVED, Event.SUBMIT_CLEARING),
            new ExpectedOutcome(State.CLEARED, null),
        new TransitionKey(State.FUNDS_RESERVED, Event.REJECT_BY_CENTRAL_BANK),
            new ExpectedOutcome(State.REJECTED, IsoReasonCode.AC04),
        new TransitionKey(State.CLEARED, Event.CONFIRM_SETTLEMENT),
            new ExpectedOutcome(State.SETTLED, null),
        new TransitionKey(State.CLEARED, Event.REJECT_BY_CENTRAL_BANK),
            new ExpectedOutcome(State.REJECTED, IsoReasonCode.AC04)
    );

    @BeforeEach
    void setUp() {
        stateMachine = new PaymentStateMachine();
    }

    /**
     * Generates the full Cartesian product of all states and events (42 combinations).
     */
    static Stream<Arguments> allStateEventCombinations() {
        return Arrays.stream(State.values())
            .flatMap(state -> Arrays.stream(Event.values())
                .map(event -> Arguments.of(state, event)));
    }

    @ParameterizedTest(name = "[{index}] State={0} + Event={1}")
    @MethodSource("allStateEventCombinations")
    @DisplayName("Exhaustive matrix check across all 42 (State x Event) pairs")
    void shouldStrictlyEnforceTransitionMatrix(State currentState, Event event) {
        TransitionResult result = stateMachine.apply(currentState, event);
        ExpectedOutcome expected = ALLOWED_TRANSITIONS.get(new TransitionKey(currentState, event));

        if (expected != null) {
            assertInstanceOf(
                TransitionResult.Transitioned.class,
                result,
                () -> "Expected valid Transitioned outcome for " + currentState + " + " + event
            );

            var transitioned = (TransitionResult.Transitioned) result;
            assertEquals(currentState, transitioned.previousState());
            assertEquals(expected.nextState(), transitioned.newState());
            assertEquals(expected.reasonCode(), transitioned.reasonCode());
        } else {
            assertInstanceOf(
                TransitionResult.InvalidTransition.class,
                result,
                () -> "Expected InvalidTransition outcome for " + currentState + " + " + event
            );

            var invalid = (TransitionResult.InvalidTransition) result;
            assertEquals(currentState, invalid.currentState());
            assertEquals(event, invalid.attemptedEvent());
            assertTrue(invalid.errorMessage().contains(currentState.name()));
            assertTrue(invalid.errorMessage().contains(event.name()));
        }
    }

    @Test
    @DisplayName("Verify happy-path end-to-end progression from INITIATED to SETTLED")
    void shouldProgressThroughCompleteHappyPathLifecycle() {
        State state = State.INITIATED;

        state = assertValidStep(state, Event.PASS_AML, State.AML_CHECKED);
        state = assertValidStep(state, Event.RESERVE_FUNDS, State.FUNDS_RESERVED);
        state = assertValidStep(state, Event.SUBMIT_CLEARING, State.CLEARED);
        state = assertValidStep(state, Event.CONFIRM_SETTLEMENT, State.SETTLED);

        assertEquals(State.SETTLED, state);
    }

    @Test
    @DisplayName("Rejects null state or null event arguments with NullPointerException")
    void shouldRejectNullArguments() {
        NullPointerException nullStateEx = assertThrows(
            NullPointerException.class,
            () -> stateMachine.apply(null, Event.PASS_AML)
        );
        assertEquals("currentState must not be null", nullStateEx.getMessage());

        NullPointerException nullEventEx = assertThrows(
            NullPointerException.class,
            () -> stateMachine.apply(State.INITIATED, null)
        );
        assertEquals("event must not be null", nullEventEx.getMessage());
    }

    private State assertValidStep(State current, Event event, State expectedNext) {
        TransitionResult result = stateMachine.apply(current, event);
        assertInstanceOf(TransitionResult.Transitioned.class, result);
        var transitioned = (TransitionResult.Transitioned) result;
        assertEquals(expectedNext, transitioned.newState());
        return transitioned.newState();
    }
}
