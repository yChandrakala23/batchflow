package dev.batchflow.limit;

import dev.batchflow.BatchflowProperties;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/** Reports how much of the shared token limit is in use. */
@Component
class LimitMetrics {
    LimitMetrics(MeterRegistry registry, TokenLimiter limiter, BatchflowProperties props) {
        Gauge.builder("batchflow.token.limit", props, BatchflowProperties::tokenLimit).register(registry);
        Gauge.builder("batchflow.token.limit.used", limiter, l -> {
            long used = l.used();
            return used < 0 ? Double.NaN : used; // unknown while waiting after Redis started empty
        }).register(registry);
    }
}
