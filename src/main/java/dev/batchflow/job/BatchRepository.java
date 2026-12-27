package dev.batchflow.job;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Creates batches and reports their progress. */
@Repository
public class BatchRepository {
    public static final List<String> STATUSES = List.of("PENDING", "RUNNING", "DONE", "DEAD", "CANCELLED");

    private final JdbcTemplate db;

    public BatchRepository(JdbcTemplate db) {
        this.db = db;
    }

    /** The same idempotency key was already used for different prompts. */
    public static class KeyReusedException extends RuntimeException {}

    public UUID create(List<String> prompts) {
        return create(null, prompts, null);
    }

    /**
     * Saves the batch and all its jobs, or nothing. If {@code key} was used before with the same prompts,
     * returns the existing batch instead of creating another.
     */
    @Transactional
    public UUID create(String name, List<String> prompts, String key) {
        UUID id = UUID.randomUUID();
        String hash = hash(prompts);
        // If two requests with one key arrive together, the second waits here until the first commits.
        int inserted = db.update("""
                INSERT INTO batches (id, name, idempotency_key, request_hash) VALUES (?, ?, ?, ?)
                ON CONFLICT (idempotency_key) DO NOTHING""", id, name, key, hash);
        if (inserted == 0) {
            Map<String, Object> existing =
                    db.queryForMap("SELECT id, request_hash FROM batches WHERE idempotency_key = ?", key);
            if (!hash.equals(existing.get("request_hash"))) throw new KeyReusedException();
            return (UUID) existing.get("id");
        }
        db.batchUpdate("INSERT INTO jobs (batch_id, prompt) VALUES (?, ?)", prompts, 500, (ps, prompt) -> {
            ps.setObject(1, id);
            ps.setString(2, prompt);
        });
        return id;
    }

    /**
     * @param jobs number of jobs per status
     * @param inputTokens null, like {@code outputTokens}, in lists: adding them up needs every job, not just an index
     */
    public record Batch(UUID id, String name, Instant createdAt, Map<String, Long> jobs, Long inputTokens,
            Long outputTokens) {}

    public Optional<Batch> find(UUID id) {
        return db.query(SELECT_BATCHES.formatted("WHERE id = ?", "coalesce(sum(input_tokens), 0)::bigint",
                "coalesce(sum(output_tokens), 0)::bigint"), BATCH, id).stream().findFirst();
    }

    /** The newest batches, or those older than {@code before}. */
    public List<Batch> newest(UUID before, int limit) {
        String older = before == null ? "" : "WHERE (created_at, id) < (SELECT created_at, id FROM batches WHERE id = ?)";
        String sql = SELECT_BATCHES.formatted(older + " ORDER BY created_at DESC, id DESC LIMIT ?", "NULL::bigint", "NULL::bigint");
        return before == null ? db.query(sql, BATCH, limit) : db.query(sql, BATCH, before, limit);
    }

    private static final String SELECT_BATCHES = """
            SELECT b.id, b.name, b.created_at, j.* FROM (SELECT * FROM batches %s) b, LATERAL (
                SELECT count(*) FILTER (WHERE status = 'PENDING') AS "PENDING", count(*) FILTER (WHERE status = 'RUNNING')
                    AS "RUNNING", count(*) FILTER (WHERE status = 'DONE') AS "DONE", count(*) FILTER (WHERE status = 'DEAD')
                    AS "DEAD", count(*) FILTER (WHERE status = 'CANCELLED') AS "CANCELLED",
                    %s AS input_tokens, %s AS output_tokens
                FROM jobs WHERE batch_id = b.id) j
            ORDER BY b.created_at DESC, b.id DESC""";

    private static final RowMapper<Batch> BATCH = (rs, row) -> {
        Map<String, Long> jobs = new LinkedHashMap<>();
        for (String status : STATUSES) {
            if (rs.getLong(status) > 0) jobs.put(status, rs.getLong(status));
        }
        return new Batch(rs.getObject("id", UUID.class), rs.getString("name"), rs.getTimestamp("created_at").toInstant(),
                jobs, rs.getObject("input_tokens", Long.class), rs.getObject("output_tokens", Long.class));
    };

    /** Number of jobs per status, or empty if the batch does not exist. */
    public Optional<Map<String, Long>> progress(UUID batchId) {
        return find(batchId).map(Batch::jobs);
    }

    public record Result(long id, String prompt, String status, String result, String lastError, int failures,
            Instant finishedAt) {}

    /**
     * Up to {@code limit} jobs of a batch in the order they were submitted, starting after job {@code afterId}.
     *
     * @param status only jobs with this status, or null for all
     */
    public List<Result> results(UUID batchId, String status, long afterId, int limit) {
        return db.query("""
                SELECT id, prompt, status, result, last_error, failures, finished_at FROM jobs
                WHERE batch_id = ? AND id > ? AND (?::text IS NULL OR status = ?) ORDER BY id LIMIT ?""",
                (rs, row) -> new Result(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                        rs.getInt(6), rs.getTimestamp(7) == null ? null : rs.getTimestamp(7).toInstant()),
                batchId, afterId, status, status, limit);
    }

    /** Gives every DEAD job of the batch a fresh set of attempts. @return how many */
    public int retryDead(UUID batchId) {
        return db.update("""
                UPDATE jobs SET status = 'PENDING', failures = 0, run_at = now(), finished_at = NULL
                WHERE batch_id = ? AND status = 'DEAD'""", batchId);
    }

    /**
     * Stops every job that is not finished. A call already in progress cannot be taken back, but its reply is
     * discarded, because saving needs the job to be RUNNING.
     *
     * @return how many
     */
    public int cancel(UUID batchId) {
        return db.update("""
                UPDATE jobs SET status = 'CANCELLED', lease_until = NULL
                WHERE batch_id = ? AND status IN ('PENDING', 'RUNNING')""", batchId);
    }

    public long queued() {
        return db.queryForObject("SELECT count(*) FROM jobs WHERE status = 'PENDING'", Long.class);
    }

    private static String hash(List<String> prompts) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            for (String prompt : prompts) {
                byte[] bytes = prompt.getBytes(StandardCharsets.UTF_8);
                // The length keeps ["ab", "c"] different from ["a", "bc"].
                sha.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                sha.update(bytes);
            }
            return HexFormat.of().formatHex(sha.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
