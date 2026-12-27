package dev.batchflow;

import dev.batchflow.job.BatchRepository;
import dev.batchflow.job.Job;
import dev.batchflow.job.JobQueue;
import dev.batchflow.limit.ReplyLengthPredictor.Mode;
import dev.batchflow.limit.TokenLimiter;
import dev.batchflow.provider.LlmProvider;
import dev.batchflow.worker.WorkerPool;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Finds where throughput stops growing. Not part of the normal tests; run it with -Dtest=ScalingBenchmark. */
class ScalingBenchmark extends IntegrationTest {
    private static final Duration WARM_UP = Duration.ofMillis(1500);
    private static final Duration MEASURE = Duration.ofSeconds(4);

    @Autowired
    JobQueue queue;
    @Autowired
    BatchRepository batches;

    /** The token limit is set far too high to matter, but each call still reserves and settles in Redis. */
    @Test
    void jobsPerSecondByWorkers() throws Exception {
        List<String> report = new ArrayList<>(List.of("provider_ms,workers,run,jobs_per_second"));
        jobsPerSecond(8, 0); // lets Java compile the code first; not recorded
        for (int run = 1; run <= 3; run++) {
            for (int providerMs : new int[] {0, 100}) {
                for (int workers : providerMs == 0 ? new int[] {1, 2, 4, 8, 16, 32} : new int[] {4, 16, 64, 128}) {
                    report.add(String.format(Locale.ROOT, "%d,%d,%d,%.0f", providerMs, workers, run,
                            jobsPerSecond(workers, providerMs)));
                }
            }
        }
        Files.write(Path.of("data/scaling_workers.csv"), report);
    }

    private double jobsPerSecond(int workers, int providerMs) throws Exception {
        emptyStores();
        for (int i = 0; i < 4; i++) batches.create(Collections.nCopies(10_000, "prompt"));
        db.execute("ANALYZE jobs");
        AtomicInteger done = new AtomicInteger();
        BatchflowProperties props = new BatchflowProperties(0, 100_000, 10, Duration.ofSeconds(30), 5, Duration.ofMillis(50),
                Duration.ofSeconds(1), Duration.ofSeconds(10), 1_000_000_000, Duration.ofSeconds(1), 10, Mode.MAXIMUM, 10,
                Duration.ofSeconds(1), null, 0);
        WorkerPool pool = new WorkerPool(queue, (prompt, max) -> {
            if (providerMs > 0) Thread.sleep(providerMs);
            done.incrementAndGet();
            return new LlmProvider.Reply("ok", 5, 5);
        }, new TokenLimiter(redis, props), props, new SimpleMeterRegistry());
        pool.start(workers);
        Thread.sleep(WARM_UP.toMillis());
        int before = done.get();
        long start = System.nanoTime();
        Thread.sleep(MEASURE.toMillis());
        double rate = (done.get() - before) / ((System.nanoTime() - start) / 1e9);
        pool.stop();
        if (done.get() >= 40_000) throw new IllegalStateException("Ran out of jobs; the result would be too low");
        return rate;
    }

    @Test
    void claimTimeAsFinishedJobsPileUp() throws Exception {
        List<String> report = new ArrayList<>(List.of("finished_jobs,claim_median_ms,claim_p95_ms"));
        batches.create(Collections.nCopies(10_000, "prompt"));
        claimTimes(); // warm-up; not recorded
        for (int finished : new int[] {0, 100_000, 1_000_000}) {
            emptyStores();
            db.execute("INSERT INTO batches (id) VALUES ('00000000-0000-0000-0000-000000000001')");
            db.update("""
                    INSERT INTO jobs (batch_id, prompt, status, fence, result)
                    SELECT '00000000-0000-0000-0000-000000000001', 'prompt', 'DONE', 1, 'ok' FROM generate_series(1, ?)""",
                    finished);
            batches.create(Collections.nCopies(10_000, "prompt"));
            db.execute("VACUUM ANALYZE jobs");
            double[] ms = claimTimes();
            report.add(String.format(Locale.ROOT, "%d,%.2f,%.2f", finished, ms[ms.length / 2], ms[ms.length * 95 / 100]));
        }
        Files.write(Path.of("data/scaling_table_size.csv"), report);
    }

    /** Claims 10 jobs 500 times. */
    private double[] claimTimes() {
        double[] ms = new double[500];
        for (int i = 0; i < ms.length; i++) {
            long start = System.nanoTime();
            List<Job> jobs = queue.claim(10, Duration.ofSeconds(30));
            ms[i] = (System.nanoTime() - start) / 1e6;
            if (jobs.size() != 10) throw new IllegalStateException("Expected 10 jobs");
        }
        java.util.Arrays.sort(ms);
        return ms;
    }
}
