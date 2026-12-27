package dev.batchflow.provider;

/** A failed provider call. Retryable: rate limits, timeouts, 5xx. Not retryable: the request itself is invalid. */
public class ProviderException extends RuntimeException {
    private final boolean retryable;

    public ProviderException(String message, boolean retryable) {
        super(message);
        this.retryable = retryable;
    }

    public boolean retryable() {
        return retryable;
    }
}
