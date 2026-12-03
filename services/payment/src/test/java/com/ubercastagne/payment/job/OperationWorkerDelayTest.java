package com.ubercastagne.payment.job;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.resilience4j.circuitbreaker.CircuitBreaker.State;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Regression of experiment E3 (30 November 2026): operations refused by the open circuit breaker were postponed by the
 * 30 s backoff cap, so after the provider came back the backlog drained over 30 more seconds (69 s > RES-1's 60 s).
 * They must wait only until the breaker may let calls through again.
 */
@Tag("regression")
class OperationWorkerDelayTest {

    private static final Instant OPENED = Instant.parse("2026-11-30T15:00:00Z");
    private static final Duration OPEN_WAIT = Duration.ofSeconds(30);
    private static final Duration NO_SPREAD = Duration.ZERO;

    @Test
    void whileOpenAnOperationWaitsForTheEndOfTheOpenPeriodOnly() {
        Instant tenSecondsLater = OPENED.plusSeconds(10);

        Duration delay = OperationWorker.delayForRefusedCall(State.OPEN, OPENED, OPEN_WAIT, tenSecondsLater, NO_SPREAD);

        assertThat(delay).isEqualTo(Duration.ofSeconds(20));
    }

    @Test
    void allOperationsRefusedDuringOneOpenPeriodBecomeDueTogether() {
        Duration early = OperationWorker.delayForRefusedCall(State.OPEN, OPENED, OPEN_WAIT, OPENED.plusSeconds(1), NO_SPREAD);
        Duration late = OperationWorker.delayForRefusedCall(State.OPEN, OPENED, OPEN_WAIT, OPENED.plusSeconds(29), NO_SPREAD);

        assertThat(OPENED.plusSeconds(1).plus(early)).isEqualTo(OPENED.plusSeconds(29).plus(late));
    }

    @Test
    void anOpenPeriodAlreadyOverGivesNoWait() {
        Duration delay = OperationWorker.delayForRefusedCall(State.OPEN, OPENED, OPEN_WAIT, OPENED.plusSeconds(45), NO_SPREAD);

        assertThat(delay).isZero();
    }

    @Test
    void halfOpenWaitsOneSecondWhileTrialCallsDecide() {
        Duration delay = OperationWorker.delayForRefusedCall(State.HALF_OPEN, OPENED, OPEN_WAIT, OPENED.plusSeconds(31), NO_SPREAD);

        assertThat(delay).isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void theRandomSpreadIsAddedSoOperationsDoNotAllComeBackAtOnce() {
        Duration spread = Duration.ofMillis(700);

        assertThat(OperationWorker.delayForRefusedCall(State.OPEN, OPENED, OPEN_WAIT, OPENED.plusSeconds(10), spread))
                .isEqualTo(Duration.ofMillis(20_700));
    }

    @Test
    void theDelayNeverReachesTheOldFixedThirtySecondsWhenTheBreakerIsAboutToClose() {
        Duration delay = OperationWorker.delayForRefusedCall(State.OPEN, OPENED, OPEN_WAIT, OPENED.plusSeconds(28), NO_SPREAD);

        assertThat(delay).isLessThan(Duration.ofSeconds(5));
    }
}
