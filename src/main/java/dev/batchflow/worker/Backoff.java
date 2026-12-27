package dev.batchflow.worker;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

/** Doubles the wait after each failure, up to a maximum, with jitter so failed jobs do not all return at once. */
final class Backoff {
    private Backoff() {}

    /** A random delay between half and all of {@code base * 2^failuresBefore}, capped at {@code max}. */
    static Duration delay(int failuresBefore, Duration base, Duration max) {
        long full = Math.min(max.toMillis(), base.toMillis() << Math.min(failuresBefore, 20));
        return Duration.ofMillis(full / 2 + ThreadLocalRandom.current().nextLong(full / 2 + 1));
    }
}
