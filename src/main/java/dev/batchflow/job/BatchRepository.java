package dev.batchflow.job;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Creates batches and reports their progress. */
@Repository
public class BatchRepository {
    private final JdbcTemplate db;

    public BatchRepository(JdbcTemplate db) {
        this.db = db;
    }

    /** The same idempotency key was already used for different prompts. */
    public static class KeyReusedException extends RuntimeException {}

    public UUID create(List<String> prompts) {
        return create(prompts, null);
    }

    /**
     * Saves the batch and all its jobs, or nothing. If {@code key} was used before with the same prompts,
     * returns the existing batch instead of creating another.
     */
    @Transactional
    public UUID create(List<String> prompts, String key) {
        UUID id = UUID.randomUUID();
        String hash = hash(prompts);
        // If two requests with one key arrive together, the second waits here until the first commits.
        int inserted = db.update("""
                INSERT INTO batches (id, idempotency_key, request_hash) VALUES (?, ?, ?)
                ON CONFLICT (idempotency_key) DO NOTHING""", id, key, hash);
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

    /** Number of jobs per status, or empty if the batch does not exist. */
    public Optional<Map<String, Long>> progress(UUID batchId) {
        Map<String, Long> counts = new LinkedHashMap<>();
        db.query("SELECT status, count(*) FROM jobs WHERE batch_id = ? GROUP BY status ORDER BY status",
                rs -> { counts.put(rs.getString(1), rs.getLong(2)); }, batchId);
        return counts.isEmpty() ? Optional.empty() : Optional.of(counts);
    }

    public record Result(long id, String prompt, String status, String result, String lastError) {}

    /** Up to {@code limit} jobs of a batch in the order they were submitted, starting after job {@code afterId}. */
    public List<Result> results(UUID batchId, long afterId, int limit) {
        return db.query("""
                SELECT id, prompt, status, result, last_error FROM jobs
                WHERE batch_id = ? AND id > ? ORDER BY id LIMIT ?""", (rs, row) -> new Result(rs.getLong(1),
                rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)), batchId, afterId, limit);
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
