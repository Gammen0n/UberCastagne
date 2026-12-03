package com.ubercastagne.payment.common;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

/** Exponential backoff from 1 s, capped, with +/- 20 % jitter so that retries do not arrive together. */
public final class Backoff {

    private static final int MAX_SHIFT = 20;

    private Backoff() {
    }

    /** @param attempt the attempt that just failed, starting at 1 */
    public static Duration after(int attempt, Duration cap) {
        long seconds = 1L << Math.clamp(attempt - 1, 0, MAX_SHIFT);
        long base = Math.min(Duration.ofSeconds(seconds).toMillis(), cap.toMillis());
        double jitter = ThreadLocalRandom.current().nextDouble(0.8, 1.2);
        return Duration.ofMillis(Math.round(base * jitter));
    }
}
