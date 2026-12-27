package dev.batchflow.job;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Reports the queue's length. Counted when metrics are read; both counts can use a partial index. */
@Component
class QueueMetrics {
    QueueMetrics(MeterRegistry registry, JdbcTemplate db) {
        for (String status : new String[] {"PENDING", "RUNNING"}) {
            Gauge.builder("batchflow.queue.jobs", db, d -> d.queryForObject(
                            "SELECT count(*) FROM jobs WHERE status = '" + status + "'", Long.class))
                    .tag("status", status).register(registry);
        }
    }
}
