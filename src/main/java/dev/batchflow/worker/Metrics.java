package dev.batchflow.worker;

import dev.batchflow.provider.LlmProvider;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;

/** What this process's workers report to Prometheus. */
final class Metrics {
    private final MeterRegistry registry;

    Metrics(MeterRegistry registry, ProviderBreaker breaker) {
        this.registry = registry;
        Gauge.builder("batchflow.provider.paused", breaker, b -> b.waitMs() > 0 ? 1 : 0)
                .description("1 while calls are paused because the provider looks down").register(registry);
    }

    /** @param outcome done, retried, postponed, dead or lost */
    void job(String outcome) {
        registry.counter("batchflow.jobs", "outcome", outcome).increment();
    }

    void recovered(int jobs) {
        registry.counter("batchflow.jobs.recovered").increment(jobs);
    }

    void tokens(LlmProvider.Reply reply) {
        registry.counter("batchflow.tokens", "type", "input").increment(reply.inputTokens());
        registry.counter("batchflow.tokens", "type", "output").increment(reply.outputTokens());
    }

    /** @param result ok, error or timeout */
    void call(String result, long startNanos) {
        timer("batchflow.provider.call", "result", result).record(Duration.ofNanos(System.nanoTime() - startNanos));
    }

    void waited(long startNanos) {
        timer("batchflow.permission.wait").record(Duration.ofNanos(System.nanoTime() - startNanos));
    }

    private Timer timer(String name, String... tags) {
        return Timer.builder(name).tags(tags).publishPercentileHistogram()
                .minimumExpectedValue(Duration.ofMillis(5)).maximumExpectedValue(Duration.ofMinutes(2)).register(registry);
    }
}
