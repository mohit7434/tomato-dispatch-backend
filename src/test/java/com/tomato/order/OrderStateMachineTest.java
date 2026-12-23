package com.tomato.order;

import org.junit.jupiter.api.Test;

import static com.tomato.order.OrderStateMachine.allowedFrom;
import static com.tomato.order.OrderStateMachine.canTransition;
import static com.tomato.order.OrderStateMachine.requireTransition;
import static com.tomato.order.OrderStatus.ACCEPTED;
import static com.tomato.order.OrderStatus.CANCELLED;
import static com.tomato.order.OrderStatus.DELIVERED;
import static com.tomato.order.OrderStatus.PICKED_UP;
import static com.tomato.order.OrderStatus.PLACED;
import static com.tomato.order.OrderStatus.READY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OrderStateMachineTest {

    @Test
    void happyPathIsAllowed() {
        assertThat(canTransition(PLACED, ACCEPTED)).isTrue();
        assertThat(canTransition(ACCEPTED, READY)).isTrue();
        assertThat(canTransition(READY, PICKED_UP)).isTrue();
        assertThat(canTransition(PICKED_UP, DELIVERED)).isTrue();
    }

    @Test
    void cancellationAllowedUntilPickedUp() {
        assertThat(canTransition(PLACED, CANCELLED)).isTrue();
        assertThat(canTransition(ACCEPTED, CANCELLED)).isTrue();
        assertThat(canTransition(READY, CANCELLED)).isTrue();
    }

    @Test
    void cancellationBlockedFromPickedUpOnward() {
        assertThat(canTransition(PICKED_UP, CANCELLED)).isFalse();
        assertThat(canTransition(DELIVERED, CANCELLED)).isFalse();
    }

    @Test
    void stepsCannotBeSkipped() {
        assertThat(canTransition(PLACED, READY)).isFalse();
        assertThat(canTransition(PLACED, PICKED_UP)).isFalse();
        assertThat(canTransition(PLACED, DELIVERED)).isFalse();
        assertThat(canTransition(ACCEPTED, PICKED_UP)).isFalse();
        assertThat(canTransition(ACCEPTED, DELIVERED)).isFalse();
        assertThat(canTransition(READY, DELIVERED)).isFalse();
    }

    @Test
    void stepsCannotGoBackwards() {
        assertThat(canTransition(ACCEPTED, PLACED)).isFalse();
        assertThat(canTransition(READY, ACCEPTED)).isFalse();
        assertThat(canTransition(PICKED_UP, READY)).isFalse();
    }

    @Test
    void noSelfTransitions() {
        for (OrderStatus status : OrderStatus.values()) {
            assertThat(canTransition(status, status)).as("self-transition of %s", status).isFalse();
        }
    }

    @Test
    void deliveredAndCancelledAreTerminal() {
        for (OrderStatus terminal : new OrderStatus[]{DELIVERED, CANCELLED}) {
            assertThat(allowedFrom(terminal)).isEmpty();
            for (OrderStatus target : OrderStatus.values()) {
                assertThat(canTransition(terminal, target)).as("%s -> %s", terminal, target).isFalse();
            }
        }
    }

    @Test
    void everyStatusHasARule() {
        for (OrderStatus status : OrderStatus.values()) {
            assertThat(allowedFrom(status)).as("rule for %s", status).isNotNull();
        }
    }

    @Test
    void requireTransitionThrowsForIllegalMove() {
        assertThatThrownBy(() -> requireTransition(PLACED, DELIVERED))
                .isInstanceOf(IllegalOrderTransitionException.class)
                .hasMessage("Cannot move order from PLACED to DELIVERED");
    }

    @Test
    void requireTransitionPassesForLegalMove() {
        requireTransition(PLACED, ACCEPTED);
    }
}
