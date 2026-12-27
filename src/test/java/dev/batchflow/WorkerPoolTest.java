package dev.batchflow;

import static org.assertj.core.api.Assertions.assertThat;

import dev.batchflow.job.BatchRepository;
import dev.batchflow.job.JobQueue;
import dev.batchflow.limit.ReplyLengthPredictor;
import dev.batchflow.limit.TokenLimiter;
import dev.batchflow.provider.LlmProvider;
import dev.batchflow.provider.ProviderException;
import dev.batchflow.worker.WorkerPool;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class WorkerPoolTest extends IntegrationTest {
    @Autowired
    JobQueue queue;
    @Autowired
    BatchRepository batches;

    private final List<WorkerPool> pools = new ArrayList<>();
    private final AtomicInteger calls = new AtomicInteger();

    @AfterEach
    void stopPools() throws InterruptedException {
        for (WorkerPool pool : pools) pool.stop();
    }

    interface Call {
        String reply(String prompt) throws InterruptedException;
    }

    private WorkerPool pool(Call provider, Duration lease, Duration timeout) {
        BatchflowProperties props = new BatchflowProperties(0, 100_000, 10, lease, 3, Duration.ofMillis(20),
                Duration.ofMillis(100), timeout, 1_000_000, Duration.ofSeconds(1), 10,
                ReplyLengthPredictor.Mode.MAXIMUM, 5, Duration.ofMillis(200), null, 0);
        WorkerPool pool = new WorkerPool(queue, (prompt, maxOutput) -> {
            calls.incrementAndGet();
            return new LlmProvider.Reply(provider.reply(prompt), 5, 5);
        }, new TokenLimiter(redis, props), props, new SimpleMeterRegistry());
        pools.add(pool);
        return pool;
    }

    private WorkerPool pool(Call provider) {
        return pool(provider, Duration.ofSeconds(30), Duration.ofSeconds(10));
    }

    private UUID submit(int jobs) {
        return batches.create(IntStream.range(0, jobs).mapToObj(i -> "prompt " + i).toList());
    }

    private Map<String, Long> waitUntilFinished(UUID batch) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        Map<String, Long> progress;
        do {
            Thread.sleep(50);
            progress = batches.progress(batch).orElseThrow();
        } while (System.nanoTime() < deadline && (progress.containsKey("PENDING") || progress.containsKey("RUNNING")));
        return progress;
    }

    @Test
    void fourWorkersFinishAThousandJobsCallingTheProviderOncePerJob() throws Exception {
        UUID batch = submit(1000);

        pool(prompt -> "echo: " + prompt).start(4);

        assertThat(waitUntilFinished(batch)).isEqualTo(Map.of("DONE", 1000L));
        assertThat(calls).hasValue(1000);
        assertThat(db.queryForObject("SELECT count(*) FROM jobs WHERE result <> 'echo: ' || prompt", Long.class)).isZero();
    }

    @Test
    void temporaryFailuresAreRetriedUntilTheyWork() throws Exception {
        UUID batch = submit(50);
        List<String> seen = java.util.Collections.synchronizedList(new ArrayList<>());

        pool(prompt -> {
            synchronized (seen) {
                boolean first = !seen.contains(prompt);
                seen.add(prompt);
                if (first && seen.size() % 2 == 0) { // never enough failures in a row to pause
                    throw new ProviderException("503", true);
                }
            }
            return "ok";
        }).start(4);

        assertThat(waitUntilFinished(batch)).isEqualTo(Map.of("DONE", 50L));
        assertThat(calls.get()).isGreaterThan(50);
        assertThat(db.queryForObject("SELECT max(failures) FROM jobs", Integer.class)).isEqualTo(1);
    }

    @Test
    void aJobThatAlwaysFailsIsTriedThreeTimesAndAnInvalidOneOnlyOnce() throws Exception {
        UUID failing = submit(1);
        pool(prompt -> {
            throw new ProviderException("503", true);
        }).start(1);
        assertThat(waitUntilFinished(failing)).isEqualTo(Map.of("DEAD", 1L));
        assertThat(calls).hasValue(3);
        pools.get(0).stop();

        calls.set(0);
        UUID invalid = submit(1);
        pool(prompt -> {
            throw new ProviderException("400 invalid prompt", false);
        }).start(1);
        assertThat(waitUntilFinished(invalid)).isEqualTo(Map.of("DEAD", 1L));
        assertThat(calls).hasValue(1);
        assertThat(db.queryForObject("SELECT last_error FROM jobs WHERE batch_id = ?", String.class, invalid))
                .isEqualTo("400 invalid prompt");
    }

    @Test
    void callsLongerThanTheLeaseAreNotGivenToAnotherWorker() throws Exception {
        UUID batch = submit(4);
        Call slow = prompt -> {
            Thread.sleep(2500);
            return "ok";
        };

        for (int i = 0; i < 2; i++) pool(slow, Duration.ofSeconds(1), Duration.ofSeconds(10)).start(2);

        assertThat(waitUntilFinished(batch)).isEqualTo(Map.of("DONE", 4L));
        assertThat(calls).hasValue(4);
    }

    @Test
    void aCallThatHangsIsStoppedAndCountsAsAFailure() throws Exception {
        UUID batch = submit(1);

        pool(prompt -> {
            Thread.sleep(60_000);
            return "never";
        }, Duration.ofSeconds(1), Duration.ofMillis(200)).start(1);

        assertThat(waitUntilFinished(batch)).isEqualTo(Map.of("DEAD", 1L));
        assertThat(calls).hasValue(3);
    }

    @Test
    void jobsLeftByADeadWorkerAreFinishedByOthers() throws Exception {
        UUID batch = submit(20);
        assertThat(queue.claim(10, Duration.ofMillis(500))).hasSize(10); // claimed, then never touched again

        pool(prompt -> "ok", Duration.ofSeconds(1), Duration.ofSeconds(10)).start(2);

        assertThat(waitUntilFinished(batch)).isEqualTo(Map.of("DONE", 20L));
    }

    @Test
    void stoppingFinishesTheCurrentCallAndHandsBackTheRest() throws Exception {
        UUID batch = submit(10);
        CountDownLatch started = new CountDownLatch(1);
        WorkerPool pool = pool(prompt -> {
            started.countDown();
            Thread.sleep(500);
            return "ok";
        });
        pool.start(1);
        assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();

        pool.stop();

        assertThat(batches.progress(batch)).contains(Map.of("DONE", 1L, "PENDING", 9L));
        assertThat(db.queryForObject("SELECT sum(failures) FROM jobs", Long.class)).isZero();
    }

    @Test
    void anOutageLongerThanAllRetriesLosesNoJobs() throws Exception {
        UUID batch = submit(3); // few, so each job would run out of attempts if test calls counted
        long start = System.nanoTime();
        AtomicInteger callsWhileDown = new AtomicInteger();

        pool(prompt -> {
            if (System.nanoTime() - start < Duration.ofSeconds(3).toNanos()) {
                callsWhileDown.incrementAndGet();
                throw new ProviderException("503", true);
            }
            return "ok";
        }).start(1);

        assertThat(waitUntilFinished(batch)).isEqualTo(Map.of("DONE", 3L));
        // 5 failures to notice, then one test per 200 ms.
        assertThat(callsWhileDown.get()).isBetween(10, 5 + 15);
    }

    @Test
    void workersPauseWhileRedisIsUnreachableAndThenContinue() throws Exception {
        var docker = REDIS.getDockerClient();
        UUID batch = submit(30);
        docker.pauseContainerCmd(REDIS.getContainerId()).exec();
        try {
            pool(prompt -> "ok").start(2);
            Thread.sleep(3000);
            assertThat(calls).hasValue(0);
        } finally {
            docker.unpauseContainerCmd(REDIS.getContainerId()).exec();
        }

        assertThat(waitUntilFinished(batch)).isEqualTo(Map.of("DONE", 30L));
        assertThat(db.queryForObject("SELECT sum(failures) FROM jobs", Long.class)).isZero();
    }
}
