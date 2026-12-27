package dev.batchflow;

import dev.batchflow.limit.ReplyLengthPredictor;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("batchflow")
public record BatchflowProperties(
        int workers,
        long maxQueuedJobs,
        int claimSize,
        Duration lease,
        int maxAttempts,
        Duration retryBase,
        Duration retryMax,
        Duration providerTimeout,
        long tokenLimit,
        Duration tokenWindow,
        int maxOutputTokens,
        ReplyLengthPredictor.Mode reservation,
        int pauseAfterFailures,
        Duration providerPause,
        Duration fakeProviderLatency,
        double fakeProviderFailureRate) {}
