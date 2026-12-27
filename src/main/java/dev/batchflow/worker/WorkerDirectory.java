package dev.batchflow.worker;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Each process with workers reports itself every few seconds; one that stops reporting disappears from the list. */
@Component
public class WorkerDirectory {
    private static final Logger log = LoggerFactory.getLogger(WorkerDirectory.class);
    private static final String PREFIX = "batchflow:process:";
    private static final Duration EXPIRY = Duration.ofSeconds(15);

    /** @param paused true while calls are paused because the provider looks down from this process */
    public record WorkerProcess(String id, int workers, int jobsHeld, boolean paused) {}

    private final String id = UUID.randomUUID().toString().substring(0, 8);
    private final StringRedisTemplate redis;
    private final WorkerPool pool;

    WorkerDirectory(StringRedisTemplate redis, WorkerPool pool) {
        this.redis = redis;
        this.pool = pool;
    }

    @Scheduled(fixedDelay = 4000)
    void report() {
        if (pool.size() == 0) return;
        try {
            redis.opsForValue().set(PREFIX + id, pool.size() + "," + pool.jobsHeld() + "," + pool.paused(), EXPIRY);
        } catch (DataAccessException e) {
            log.debug("Could not report this process", e); // it reports again shortly
        }
    }

    public List<WorkerProcess> online() {
        List<WorkerProcess> found = new ArrayList<>();
        try (Cursor<String> keys = redis.scan(ScanOptions.scanOptions().match(PREFIX + "*").count(100).build())) {
            while (keys.hasNext()) {
                String key = keys.next();
                String value = redis.opsForValue().get(key);
                if (value == null) continue; // expired since the scan
                String[] parts = value.split(",");
                found.add(new WorkerProcess(key.substring(PREFIX.length()), Integer.parseInt(parts[0]),
                        Integer.parseInt(parts[1]), Boolean.parseBoolean(parts[2])));
            }
        }
        found.sort(Comparator.comparing(WorkerProcess::id));
        return found;
    }
}
