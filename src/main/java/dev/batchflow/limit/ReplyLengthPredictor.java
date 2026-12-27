package dev.batchflow.limit;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Decides how many output tokens to reserve for a call, from the lengths of earlier replies.
 * Each process learns by itself and starts again after a restart.
 */
public class ReplyLengthPredictor {
    public enum Mode {
        /** Always the most the call may use. The limit is never exceeded, but much of it may sit unused. */
        MAXIMUM,
        /** The average of recent replies of all batches. About half of the replies are longer. */
        AVERAGE,
        /** A length that 95% of recent replies in the same batch stayed under: prompts in a batch are usually alike. */
        PREDICTED
    }

    static final int MIN_SAMPLES = 20;
    private static final int RECENT = 200;
    private static final int MAX_BATCHES = 1000;
    private static final double QUANTILE = 0.95;

    private final Mode mode;
    private final Recent all = new Recent();
    private final Map<UUID, Recent> byBatch = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<UUID, Recent> eldest) {
            return size() > MAX_BATCHES;
        }
    };

    public ReplyLengthPredictor(Mode mode) {
        this.mode = mode;
    }

    /** Until enough replies have been seen, this is {@code maxOutputTokens}. */
    public synchronized long outputTokens(UUID batch, int maxOutputTokens) {
        Recent seen = mode == Mode.AVERAGE ? all : byBatch.get(batch);
        if (mode == Mode.MAXIMUM || seen == null || seen.count < MIN_SAMPLES) return maxOutputTokens;
        return Math.min(maxOutputTokens, mode == Mode.AVERAGE ? seen.average() : seen.quantile(QUANTILE));
    }

    public synchronized void record(UUID batch, long outputTokens) {
        all.add(outputTokens);
        byBatch.computeIfAbsent(batch, id -> new Recent()).add(outputTokens);
    }

    /** The last {@value #RECENT} lengths. */
    private static final class Recent {
        private final long[] lengths = new long[RECENT];
        private int count;
        private int next;

        void add(long length) {
            lengths[next] = length;
            next = (next + 1) % RECENT;
            count = Math.min(count + 1, RECENT);
        }

        long average() {
            return Math.round(Arrays.stream(lengths, 0, count).average().orElseThrow());
        }

        long quantile(double q) {
            long[] sorted = Arrays.copyOf(lengths, count);
            Arrays.sort(sorted);
            return sorted[(int) Math.ceil(q * count) - 1];
        }
    }
}
