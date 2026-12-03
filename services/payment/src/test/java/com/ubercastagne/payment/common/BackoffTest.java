package com.ubercastagne.payment.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class BackoffTest {

    private static final Duration CAP = Duration.ofMinutes(5);

    @Test
    void doublesFromOneSecondWithJitter() {
        assertThat(Backoff.after(1, CAP)).isBetween(Duration.ofMillis(800), Duration.ofMillis(1200));
        assertThat(Backoff.after(2, CAP)).isBetween(Duration.ofMillis(1600), Duration.ofMillis(2400));
        assertThat(Backoff.after(3, CAP)).isBetween(Duration.ofMillis(3200), Duration.ofMillis(4800));
    }

    @Test
    void neverGoesPastTheCapEvenForHugeAttemptNumbers() {
        assertThat(Backoff.after(12, CAP)).isLessThanOrEqualTo(CAP.multipliedBy(12).dividedBy(10));
        assertThat(Backoff.after(Integer.MAX_VALUE, CAP)).isGreaterThan(Duration.ZERO)
                .isLessThanOrEqualTo(CAP.multipliedBy(12).dividedBy(10));
    }
}
