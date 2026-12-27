package dev.batchflow;

import static org.assertj.core.api.Assertions.assertThat;

import dev.batchflow.job.BatchRepository;
import dev.batchflow.job.JobQueue;
import dev.batchflow.limit.ReplyLengthPredictor;
import dev.batchflow.limit.TokenLimiter;
import dev.batchflow.provider.LlmProvider;
import dev.batchflow.worker.WorkerPool;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Limit 100 tokens per 500 ms, calls of at most 300 ms, unless a test says otherwise. */
class TokenLimiterTest extends IntegrationTest {
    @Autowired
    JobQueue queue;
    @Autowired
    BatchRepository batches;

    private static BatchflowProperties props(long limit, Duration window, Duration maxCall, int maxOutput) {
        return props(limit, window, maxCall, maxOutput, ReplyLengthPredictor.Mode.MAXIMUM);
    }

    private static BatchflowProperties props(long limit, Duration window, Duration maxCall, int maxOutput,
            ReplyLengthPredictor.Mode mode) {
        return new BatchflowProperties(0, 100_000, 5, Duration.ofSeconds(30), 3, Duration.ofMillis(20), Duration.ofMillis(100),
                maxCall, limit, window, maxOutput, mode, 5, Duration.ofMillis(200), null, 0);
    }

    private TokenLimiter limiter() {
        return new TokenLimiter(redis, props(100, Duration.ofMillis(500), Duration.ofMillis(300), 10));
    }

    @Test
    void refusesWhatDoesNotFitAndSaysHowLongToWait() {
        TokenLimiter limiter = limiter();

        assertThat(limiter.reserve("a", 60)).isZero();
        assertThat(limiter.reserve("b", 41)).isBetween(1L, 800L);
        assertThat(limiter.reserve("b", 40)).isZero();
        assertThat(limiter.reserve("c", 101)).isEqualTo(TokenLimiter.NEVER);
    }

    @Test
    void settlingFreesUnusedTokensAtOnceAndMayBeRepeated() {
        TokenLimiter limiter = limiter();
        limiter.reserve("a", 100);

        limiter.settle("a", 30);
        limiter.settle("a", 30);

        assertThat(limiter.reserve("b", 71)).isPositive();
        assertThat(limiter.reserve("b", 70)).isZero();
    }

    @Test
    void repeatingAReservationChargesOnceAndCancellingRemovesIt() {
        TokenLimiter limiter = limiter();
        assertThat(limiter.reserve("a", 60)).isZero();
        assertThat(limiter.reserve("a", 60)).isZero();
        assertThat(limiter.reserve("b", 40)).isZero();

        limiter.cancel("a");

        assertThat(limiter.reserve("c", 60)).isZero();
        assertThat(limiter.reserve("a", 60)).as("cancelled, so it must be charged again").isPositive();
    }

    @Test
    void settledTokensCountForOneWindowAndUnsettledOnesUntilTheCallMustBeOver() throws Exception {
        TokenLimiter limiter = new TokenLimiter(redis, props(100, Duration.ofSeconds(1), Duration.ofSeconds(4), 10));
        limiter.reserve("settled", 50);
        limiter.reserve("crashed", 50);
        limiter.settle("settled", 50);

        assertThat(limiter.reserve("x", 50)).isBetween(1L, 1000L);
        Thread.sleep(1100);
        assertThat(limiter.reserve("x", 50)).isZero();
        limiter.cancel("x");
        long wait = limiter.reserve("y", 100);
        assertThat(wait).as("the crashed call may still be running").isBetween(1L, 4000L);
        Thread.sleep(wait + 50);
        assertThat(limiter.reserve("y", 100)).isZero();
    }

    @Test
    void waitsAfterRedisLostItsData() throws Exception {
        redis.delete("{batchflow:tokens}:meta");
        TokenLimiter limiter = limiter();

        assertThat(limiter.reserve("a", 1)).isBetween(1L, 800L);
        Thread.sleep(850);
        assertThat(limiter.reserve("a", 1)).isZero();
    }

    @Test
    void predictionLetsMoreCallsRunAtOnceUnderTheSameLimit() throws Exception {
        assertThat(mostCallsAtOnce(ReplyLengthPredictor.Mode.MAXIMUM)).isEqualTo(1);
        assertThat(mostCallsAtOnce(ReplyLengthPredictor.Mode.PREDICTED)).isGreaterThan(1);
    }

    /** One call may use up to 610 of 1000 tokens, but really uses 10. */
    private int mostCallsAtOnce(ReplyLengthPredictor.Mode mode) throws Exception {
        BatchflowProperties props = props(1000, Duration.ofMillis(200), Duration.ofSeconds(5), 600, mode);
        AtomicInteger now = new AtomicInteger(), most = new AtomicInteger();
        UUID batch = batches.create(Collections.nCopies(60, "0123456789"));
        WorkerPool pool = new WorkerPool(queue, (prompt, max) -> {
            most.accumulateAndGet(now.incrementAndGet(), Math::max);
            Thread.sleep(30);
            now.decrementAndGet();
            return new LlmProvider.Reply("ok", 5, 5);
        }, new TokenLimiter(redis, props), props, new SimpleMeterRegistry());
        pool.start(4);
        try {
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (System.nanoTime() < deadline && !batches.progress(batch).orElseThrow().equals(Map.of("DONE", 60L))) {
                Thread.sleep(20);
            }
        } finally {
            pool.stop();
        }
        assertThat(batches.progress(batch)).contains(Map.of("DONE", 60L));
        return most.get();
    }

    private record Used(long start, long end, long tokens) {}

    @Test
    void manyPoolsTogetherStayUnderOneLimitAndUseMostOfIt() throws Exception {
        long limit = 2000;
        BatchflowProperties props = props(limit, Duration.ofSeconds(1), Duration.ofSeconds(1), 60);
        ConcurrentLinkedQueue<Used> used = new ConcurrentLinkedQueue<>();
        LlmProvider provider = (prompt, maxOutput) -> {
            long start = System.nanoTime();
            Thread.sleep(ThreadLocalRandom.current().nextInt(10, 60));
            long tokens = 5 + ThreadLocalRandom.current().nextInt(maxOutput);
            used.add(new Used(start, System.nanoTime(), tokens));
            return new LlmProvider.Reply("ok", 0, tokens);
        };
        UUID batch = batches.create(IntStream.range(0, 300).mapToObj(i -> "prompt " + i).toList());

        // Each pool has its own limiter object, as separate processes would: only Redis is shared.
        List<WorkerPool> pools = new ArrayList<>();
        for (int i = 0; i < 4; i++) pools.add(new WorkerPool(queue, provider, new TokenLimiter(redis, props), props, new SimpleMeterRegistry()));
        try {
            for (WorkerPool pool : pools) pool.start(4);
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (System.nanoTime() < deadline && !batches.progress(batch).orElseThrow().equals(Map.of("DONE", 300L))) {
                Thread.sleep(50);
            }
        } finally {
            for (WorkerPool pool : pools) pool.stop();
        }

        assertThat(batches.progress(batch)).contains(Map.of("DONE", 300L));
        // We cannot know whether a provider counts tokens when a call starts or ends, so check both.
        long busiest = Math.max(busiestSecond(used, Used::start), busiestSecond(used, Used::end));
        assertThat(busiest).isLessThanOrEqualTo(limit).isGreaterThan(limit * 6 / 10);
    }

    private static long busiestSecond(Iterable<Used> used, java.util.function.ToLongFunction<Used> time) {
        List<Used> sorted = new ArrayList<>();
        used.forEach(sorted::add);
        sorted.sort(Comparator.comparingLong(time));
        long sum = 0, most = 0;
        for (int first = 0, last = 0; last < sorted.size(); last++) {
            sum += sorted.get(last).tokens();
            // 5 ms less than a second allows for clock rounding between Redis and Java
            while (time.applyAsLong(sorted.get(last)) - time.applyAsLong(sorted.get(first)) >= 995_000_000L) {
                sum -= sorted.get(first++).tokens();
            }
            most = Math.max(most, sum);
        }
        return most;
    }
}
