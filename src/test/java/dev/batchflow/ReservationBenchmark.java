package dev.batchflow;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.batchflow.job.BatchRepository;
import dev.batchflow.job.JobQueue;
import dev.batchflow.limit.ReplyLengthPredictor.Mode;
import dev.batchflow.limit.TokenLimiter;
import dev.batchflow.provider.LlmProvider;
import dev.batchflow.worker.WorkerPool;
import java.nio.file.Files;
import java.nio.file.Path;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.ToLongFunction;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.json.JsonMapper;

/**
 * Compares the three ways to reserve tokens. Not part of the normal tests; run it with -Dtest=ReservationBenchmark.
 *
 * <p>Reply lengths are drawn from data/reply_lengths.jsonl (a real model). The provider is simulated and time runs 15
 * times faster: a 60 s window lasts 4 s, and 20 ms per output token plus 0.5 s per call become 1.33 ms and 33 ms.
 */
class ReservationBenchmark extends IntegrationTest {
    record Sample(String task, @JsonProperty("input_tokens") int input, @JsonProperty("output_tokens") int output) {}

    record Used(long start, long end, long tokens) {}

    static final int JOBS_PER_TASK = 120;
    static final int WORKERS = 32;
    static final long LIMIT = 10_000;
    static final long WINDOW_NS = 4_000_000_000L;

    @Autowired
    JobQueue queue;
    @Autowired
    BatchRepository batches;

    @Test
    void compare() throws Exception {
        JsonMapper json = JsonMapper.builder()
                .disable(tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
        List<Sample> samples = new ArrayList<>();
        for (String line : Files.readAllLines(Path.of("data/reply_lengths.jsonl"))) {
            samples.add(json.readValue(line, Sample.class));
        }
        List<String> report = new ArrayList<>();
        report.add("max_output,mode,seed,seconds,limit_used_pct,busiest_window_pct,time_over_limit_pct");
        for (int maxOutput : new int[] {512, 2048}) {
            for (int seed = 1; seed <= 3; seed++) {
                for (Mode mode : Mode.values()) report.add(run(samples, mode, maxOutput, seed));
            }
        }
        Files.write(Path.of("data/reservation_benchmark.csv"), report);
        report.forEach(System.out::println);
    }

    private String run(List<Sample> samples, Mode mode, int maxOutput, int seed) throws Exception {
        emptyStores();
        // The same seed gives every mode exactly the same jobs in the same order.
        Random random = new Random(seed);
        Map<String, List<Sample>> byTask = samples.stream()
                .collect(Collectors.groupingBy(Sample::task, TreeMap::new, Collectors.toList()));
        for (List<Sample> task : byTask.values()) {
            List<String> prompts = new ArrayList<>();
            for (int i = 0; i < JOBS_PER_TASK; i++) {
                Sample s = task.get(random.nextInt(task.size()));
                prompts.add(s.input() + "," + s.output());
            }
            batches.create(prompts);
        }
        db.update("UPDATE jobs SET run_at = now() - ((id * 7919 + ?) % 10007) * interval '1 millisecond'", seed);

        ConcurrentLinkedQueue<Used> used = new ConcurrentLinkedQueue<>();
        LlmProvider provider = new LlmProvider() {
            @Override
            public Reply complete(String prompt, int max) throws InterruptedException {
                String[] counts = prompt.split(",");
                int input = Integer.parseInt(counts[0]), output = Integer.parseInt(counts[1]);
                long start = System.nanoTime();
                Thread.sleep(33 + output * 4L / 3);
                used.add(new Used(start, System.nanoTime(), input + output));
                return new Reply("ok", input, output);
            }

            @Override
            public long maxInputTokens(String prompt) {
                return Long.parseLong(prompt.split(",")[0]); // exact, so that only output reservations differ
            }
        };
        BatchflowProperties props = new BatchflowProperties(0, 100_000, 1, Duration.ofSeconds(30), 5, Duration.ofMillis(50),
                Duration.ofSeconds(1), Duration.ofSeconds(4), LIMIT, Duration.ofNanos(WINDOW_NS), maxOutput, mode, 10,
                Duration.ofSeconds(1), null, 0);
        WorkerPool pool = new WorkerPool(queue, provider, new TokenLimiter(redis, props), props, new SimpleMeterRegistry());
        long start = System.nanoTime();
        pool.start(WORKERS);
        try {
            while (used.size() < JOBS_PER_TASK * byTask.size()) {
                if (System.nanoTime() - start > Duration.ofMinutes(3).toNanos()) throw new IllegalStateException("stuck");
                Thread.sleep(20);
            }
        } finally {
            pool.stop();
        }

        List<Used> byEnd = sorted(used, Used::end);
        double seconds = (byEnd.get(byEnd.size() - 1).end() - start) / 1e9;
        // Steady state: skip the first window, which starts with the whole limit free, and the last 10% of calls.
        long from = byEnd.get(0).start() + WINDOW_NS, to = byEnd.get(byEnd.size() * 9 / 10).end();
        long steady = byEnd.stream().filter(u -> u.end() >= from && u.end() < to).mapToLong(Used::tokens).sum();
        double limitUsed = 100.0 * steady / LIMIT * WINDOW_NS / (to - from);
        double[] byStartTime = overLimit(sorted(used, Used::start), Used::start);
        double[] byEndTime = overLimit(byEnd, Used::end);
        return String.format(java.util.Locale.ROOT, "%d,%s,%d,%.1f,%.1f,%.1f,%.2f", maxOutput, mode, seed, seconds, limitUsed,
                Math.max(byStartTime[0], byEndTime[0]), Math.max(byStartTime[1], byEndTime[1]));
    }

    private static List<Used> sorted(Iterable<Used> used, ToLongFunction<Used> time) {
        List<Used> list = new ArrayList<>();
        used.forEach(list::add);
        list.sort(Comparator.comparingLong(time));
        return list;
    }

    /** Busiest window and share of time over the limit, both in percent. */
    private static double[] overLimit(List<Used> used, ToLongFunction<Used> time) {
        long window = WINDOW_NS - 5_000_000; // allows for clock rounding between Redis and Java
        long sum = 0, most = 0, over = 0;
        for (int first = 0, i = 0; i < used.size(); i++) {
            long now = time.applyAsLong(used.get(i));
            sum += used.get(i).tokens();
            while (now - time.applyAsLong(used.get(first)) >= window) sum -= used.get(first++).tokens();
            most = Math.max(most, sum);
            if (sum > LIMIT && i + 1 < used.size()) {
                // Over until enough old calls leave the window, or the next call arrives.
                long next = time.applyAsLong(used.get(i + 1)), left = sum, until = next;
                for (int k = first; k <= i && left > LIMIT; k++) {
                    until = Math.min(next, time.applyAsLong(used.get(k)) + window);
                    left -= used.get(k).tokens();
                }
                over += until - now;
            }
        }
        long total = time.applyAsLong(used.get(used.size() - 1)) - time.applyAsLong(used.get(0));
        return new double[] {100.0 * most / LIMIT, 100.0 * over / total};
    }
}
