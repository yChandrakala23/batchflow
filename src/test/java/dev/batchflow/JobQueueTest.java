package dev.batchflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import dev.batchflow.job.BatchRepository;
import dev.batchflow.job.Job;
import dev.batchflow.job.JobQueue;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** The specification for JobQueue. Make these pass from top to bottom. */
class JobQueueTest extends IntegrationTest {
    static final Duration LEASE = Duration.ofSeconds(30);

    @Autowired
    JobQueue queue;
    @Autowired
    BatchRepository batches;

    private void submit(int jobs) {
        batches.create(IntStream.range(0, jobs).mapToObj(i -> "prompt " + i).toList());
    }

    @Test
    void claimMarksTheJobAsRunningWithALease() {
        submit(1);

        List<Job> claimed = queue.claim(10, LEASE);

        assertThat(claimed).singleElement().satisfies(job -> {
            assertThat(job.prompt()).isEqualTo("prompt 0");
            assertThat(job.fence()).isEqualTo(1);
        });
        assertThat(db.queryForObject("""
                SELECT status = 'RUNNING' AND fence = 1
                   AND lease_until BETWEEN now() + interval '20 seconds' AND now() + interval '30 seconds'
                FROM jobs""", Boolean.class)).isTrue();
    }

    @Test
    void claimTakesAtMostTheLimitAndNeverTheSameJobTwice() {
        submit(5);

        assertThat(queue.claim(3, LEASE)).hasSize(3);
        assertThat(queue.claim(3, LEASE)).hasSize(2);
        assertThat(queue.claim(3, LEASE)).isEmpty();
    }

    @Test
    void claimTakesTheOldestDueJobsAndSkipsFutureOnes() {
        submit(3);
        db.update("UPDATE jobs SET run_at = now() + interval '1 hour' WHERE id = 1");
        db.update("UPDATE jobs SET run_at = now() - interval '1 hour' WHERE id = 3");

        assertThat(queue.claim(1, LEASE)).extracting(Job::id).containsExactly(3L);
        assertThat(queue.claim(10, LEASE)).extracting(Job::id).containsExactly(2L);
    }

    @Test
    void claimDoesNotWaitForRowsLockedByAnotherWorker() throws Exception {
        submit(2);
        try (Connection other = db.getDataSource().getConnection()) {
            other.setAutoCommit(false);
            other.createStatement().executeQuery("SELECT * FROM jobs WHERE id = 1 FOR UPDATE");

            List<Job> claimed = assertTimeoutPreemptively(Duration.ofSeconds(3), () -> queue.claim(10, LEASE));

            assertThat(claimed).extracting(Job::id).containsExactly(2L);
            other.rollback();
        }
    }

    @Test
    void concurrentWorkersNeverClaimTheSameJob() throws Exception {
        submit(1000);
        int workers = 8;
        CyclicBarrier startTogether = new CyclicBarrier(workers);
        Callable<List<Long>> claimUntilEmpty = () -> {
            List<Long> ids = new ArrayList<>();
            startTogether.await();
            for (List<Job> jobs; !(jobs = queue.claim(10, LEASE)).isEmpty(); ) {
                jobs.forEach(job -> ids.add(job.id()));
            }
            return ids;
        };

        List<Long> all = new ArrayList<>();
        ExecutorService threads = Executors.newFixedThreadPool(workers);
        try {
            for (Future<List<Long>> ids : threads.invokeAll(java.util.Collections.nCopies(workers, claimUntilEmpty))) {
                all.addAll(ids.get());
            }
        } finally {
            threads.shutdownNow();
        }

        assertThat(all).hasSize(1000).doesNotHaveDuplicates();
    }

    @Test
    void completeSavesTheResult() {
        submit(1);
        Job job = queue.claim(1, LEASE).get(0);

        assertThat(queue.complete(job, "answer", 1, 1)).isTrue();

        assertThat(db.queryForMap("SELECT status, result FROM jobs"))
                .containsEntry("status", "DONE").containsEntry("result", "answer");
    }

    @Test
    void completeIsRejectedOnceAnotherWorkerOwnsTheJob() {
        submit(1);
        Job old = queue.claim(1, LEASE).get(0);
        db.update("UPDATE jobs SET fence = fence + 1"); // as if another worker had claimed it since

        assertThat(queue.complete(old, "late answer", 1, 1)).isFalse();

        assertThat(db.queryForMap("SELECT status, result FROM jobs"))
                .containsEntry("status", "RUNNING").containsEntry("result", null);
    }

    @Test
    void completingTwiceKeepsTheFirstResult() {
        submit(1);
        Job job = queue.claim(1, LEASE).get(0);

        assertThat(queue.complete(job, "first", 1, 1)).isTrue();
        assertThat(queue.complete(job, "second", 1, 1)).isFalse();

        assertThat(db.queryForObject("SELECT result FROM jobs", String.class)).isEqualTo("first");
    }
}
