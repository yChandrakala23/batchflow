package dev.batchflow.job;

import java.time.Duration;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Hands jobs to workers so that each job has one owner at a time. */
@Repository
public class JobQueue {
    private final JdbcClient db;

    public JobQueue(JdbcClient db) {
        this.db = db;
    }

    /**
     * Claims up to {@code limit} due PENDING jobs for one worker, oldest {@code run_at} first.
     * Each claimed job becomes RUNNING, its fence goes up by one and its lease ends {@code lease} from now.
     * Concurrent callers must never receive the same job, and must not wait for each other's rows.
     */
    public List<Job> claim(int limit, Duration lease) {
        // One statement, so choosing and marking the rows cannot be interleaved with another worker's claim.
        // FOR UPDATE locks the chosen rows; SKIP LOCKED passes over rows another worker is claiming right now.
        return db.sql("""
                UPDATE jobs
                SET status = 'RUNNING',
                    fence = fence + 1,
                    lease_until = now() + :leaseMs * interval '1 millisecond'
                WHERE id IN (
                    SELECT id FROM jobs
                    WHERE status = 'PENDING' AND run_at <= now()
                    ORDER BY run_at, id
                    LIMIT :limit
                    FOR UPDATE SKIP LOCKED)
                RETURNING id, batch_id, prompt, fence, failures""")
                .param("leaseMs", lease.toMillis())
                .param("limit", limit)
                .query(Job.class)
                .list();
    }

    /**
     * Stores the result and marks the job DONE, but only if {@code job.fence()} is still the current claim.
     *
     * @return false if this worker no longer owns the job; the result is then discarded
     */
    public boolean complete(Job job, String result, long inputTokens, long outputTokens) {
        // If the job was claimed again, its fence is higher and this matches no row.
        int updated = db.sql("""
                UPDATE jobs
                SET status = 'DONE', result = :result, input_tokens = :input, output_tokens = :output,
                    finished_at = now(), lease_until = NULL
                WHERE id = :id AND fence = :fence AND status = 'RUNNING'""")
                .param("result", result)
                .param("input", inputTokens)
                .param("output", outputTokens)
                .param("id", job.id())
                .param("fence", job.fence())
                .update();
        return updated == 1;
    }

    /** Extends the lease of a job still being worked on. @return false if this worker no longer owns it */
    public boolean renew(Job job, Duration lease) {
        return db.sql("""
                UPDATE jobs SET lease_until = now() + :leaseMs * interval '1 millisecond'
                WHERE id = :id AND fence = :fence AND status = 'RUNNING'""")
                .param("leaseMs", lease.toMillis())
                .param("id", job.id())
                .param("fence", job.fence())
                .update() == 1;
    }

    /** Records a failed attempt and makes the job claimable again after {@code delay}. */
    public boolean retryLater(Job job, String error, Duration delay) {
        return db.sql("""
                UPDATE jobs
                SET status = 'PENDING', failures = failures + 1, last_error = :error, lease_until = NULL,
                    run_at = now() + :delayMs * interval '1 millisecond'
                WHERE id = :id AND fence = :fence AND status = 'RUNNING'""")
                .param("error", error)
                .param("delayMs", delay.toMillis())
                .param("id", job.id())
                .param("fence", job.fence())
                .update() == 1;
    }

    /** Makes the job claimable again after {@code delay} without counting a failure: the job is not to blame. */
    public boolean postpone(Job job, String error, Duration delay) {
        return db.sql("""
                UPDATE jobs
                SET status = 'PENDING', last_error = :error, lease_until = NULL,
                    run_at = now() + :delayMs * interval '1 millisecond'
                WHERE id = :id AND fence = :fence AND status = 'RUNNING'""")
                .param("error", error)
                .param("delayMs", delay.toMillis())
                .param("id", job.id())
                .param("fence", job.fence())
                .update() == 1;
    }

    /** Records a failed attempt and marks the job DEAD: it is kept with its error, but never tried again. */
    public boolean giveUp(Job job, String error) {
        return db.sql("""
                UPDATE jobs
                SET status = 'DEAD', failures = failures + 1, last_error = :error, finished_at = now(), lease_until = NULL
                WHERE id = :id AND fence = :fence AND status = 'RUNNING'""")
                .param("error", error)
                .param("id", job.id())
                .param("fence", job.fence())
                .update() == 1;
    }

    /** Hands back a job that was claimed but not started. This is not a failure. */
    public boolean release(Job job) {
        return db.sql("""
                UPDATE jobs SET status = 'PENDING', lease_until = NULL
                WHERE id = :id AND fence = :fence AND status = 'RUNNING'""")
                .param("id", job.id())
                .param("fence", job.fence())
                .update() == 1;
    }

    /**
     * Finds jobs whose lease ran out and makes them claimable again. This counts as a failure, so a job that
     * crashes every worker it meets ends up DEAD instead of crashing them forever.
     */
    public int recoverExpired(int maxAttempts) {
        return db.sql("""
                UPDATE jobs
                SET status = CASE WHEN failures + 1 >= :maxAttempts THEN 'DEAD' ELSE 'PENDING' END,
                    finished_at = CASE WHEN failures + 1 >= :maxAttempts THEN now() END,
                    failures = failures + 1, last_error = 'Worker stopped renewing the lease',
                    lease_until = NULL, run_at = now()
                WHERE id IN (
                    SELECT id FROM jobs
                    WHERE status = 'RUNNING' AND lease_until < now()
                    ORDER BY lease_until
                    LIMIT 1000
                    FOR UPDATE SKIP LOCKED)""")
                .param("maxAttempts", maxAttempts)
                .update();
    }
}
