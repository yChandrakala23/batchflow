package dev.batchflow.api;

import dev.batchflow.BatchflowProperties;
import dev.batchflow.limit.TokenLimiter;
import dev.batchflow.worker.WorkerDirectory;
import java.security.Principal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** What the console's first page shows. */
@RestController
class OverviewController {
    private static final long CACHE_NANOS = 1_500_000_000L;

    record Minute(Instant start, long done, long failed) {}

    /** @param used null during the wait after Redis started empty */
    record Tokens(Long used, long limit, long windowSeconds) {}

    /**
     * @param waitingSeconds how long the oldest job that could run has been waiting
     * @param tokens null, like {@code processes}, if Redis cannot be reached
     */
    record Overview(long pending, long running, long waitingSeconds, List<Minute> lastHour, Tokens tokens,
            List<WorkerDirectory.WorkerProcess> processes) {}

    private final JdbcTemplate db;
    private final TokenLimiter limiter;
    private final WorkerDirectory directory;
    private final BatchflowProperties props;
    private Overview cached;
    private long cachedAt;

    OverviewController(JdbcTemplate db, TokenLimiter limiter, WorkerDirectory directory, BatchflowProperties props) {
        this.db = db;
        this.limiter = limiter;
        this.directory = directory;
        this.props = props;
    }

    /** Used by the console to find out whether the visitor is signed in. */
    @GetMapping("/session")
    Map<String, String> session(Principal user) {
        return Map.of("user", user.getName());
    }

    /** Cached briefly, so many open consoles cost the database no more than one. */
    @GetMapping("/overview")
    synchronized Overview overview() {
        if (cached == null || System.nanoTime() - cachedAt > CACHE_NANOS) {
            cached = load();
            cachedAt = System.nanoTime();
        }
        return cached;
    }

    private Overview load() {
        List<Minute> lastHour = db.query("""
                SELECT m, count(j.status) FILTER (WHERE j.status = 'DONE'), count(j.status) FILTER (WHERE j.status = 'DEAD')
                FROM generate_series(date_trunc('minute', now()) - interval '59 minutes', now(), interval '1 minute') m
                LEFT JOIN (SELECT date_trunc('minute', finished_at) AS minute, status FROM jobs
                           WHERE finished_at >= date_trunc('minute', now()) - interval '59 minutes') j ON j.minute = m
                GROUP BY m ORDER BY m""",
                (rs, row) -> new Minute(rs.getTimestamp(1).toInstant(), rs.getLong(2), rs.getLong(3)));
        Tokens tokens = null;
        List<WorkerDirectory.WorkerProcess> processes = null;
        try {
            long used = limiter.used();
            tokens = new Tokens(used < 0 ? null : used, props.tokenLimit(), props.tokenWindow().toSeconds());
            processes = directory.online();
        } catch (DataAccessException e) {
            tokens = null; // the console says that Redis cannot be reached
        }
        return new Overview(count("PENDING"), count("RUNNING"), db.queryForObject("""
                SELECT coalesce(greatest(0, extract(epoch FROM now() - min(run_at))), 0)::bigint
                FROM jobs WHERE status = 'PENDING'""", Long.class), lastHour, tokens, processes);
    }

    private long count(String status) {
        return db.queryForObject("SELECT count(*) FROM jobs WHERE status = '" + status + "'", Long.class);
    }
}
