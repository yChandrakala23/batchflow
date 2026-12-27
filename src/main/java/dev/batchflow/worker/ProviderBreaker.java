package dev.batchflow.worker;

import java.time.Duration;

/**
 * Pauses calls after several failures in a row. When the pause ends, one call is let through as a test: success
 * resumes normal work, failure starts another pause. Each process has its own.
 */
final class ProviderBreaker {
    private final int threshold;
    private final long pauseNanos;
    private int failuresInARow;
    private boolean open;
    private long nextTest;

    ProviderBreaker(int threshold, Duration pause) {
        this.threshold = threshold;
        this.pauseNanos = pause.toNanos();
    }

    /** How long to wait before a call may be allowed; 0 if it may be now. */
    synchronized long waitMs() {
        return open ? Math.max(0, (nextTest - System.nanoTime() + 999_999) / 1_000_000) : 0;
    }

    /** Asks to make a call now. While open, only one caller per pause gets a yes. */
    synchronized boolean tryCall() {
        if (!open) return true;
        if (waitMs() > 0) return false;
        nextTest = System.nanoTime() + pauseNanos;
        return true;
    }

    /** @return true if this closed the breaker */
    synchronized boolean succeeded() {
        boolean wasOpen = open;
        open = false;
        failuresInARow = 0;
        return wasOpen;
    }

    /** @return true if the provider is now considered down */
    synchronized boolean failed() {
        if (++failuresInARow >= threshold) {
            open = true;
            nextTest = System.nanoTime() + pauseNanos;
        }
        return open;
    }
}
