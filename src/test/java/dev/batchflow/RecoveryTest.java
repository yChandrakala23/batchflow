package dev.batchflow;

import static org.assertj.core.api.Assertions.assertThat;

import dev.batchflow.job.BatchRepository;
import dev.batchflow.job.Job;
import dev.batchflow.job.JobQueue;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** What happens to a single job when its worker dies, is slow, or the provider call fails. */
class RecoveryTest extends IntegrationTest {
    static final Duration LEASE = Duration.ofSeconds(30);

    @Autowired
    JobQueue queue;
    @Autowired
    BatchRepository batches;

    @BeforeEach
    void oneJob() {
        batches.create(List.of("prompt"));
    }

    private Job claim() {
        return queue.claim(1, LEASE).get(0);
    }

    private void expireLease() {
        db.update("UPDATE jobs SET lease_until = now() - interval '1 second'");
    }

    private void assertJob(String status, int failures) {
        assertThat(db.queryForMap("SELECT status, failures FROM jobs"))
                .containsEntry("status", status).containsEntry("failures", failures);
    }

    @Test
    void anExpiredJobIsRecoveredAndOnlyItsNewOwnerCanFinishIt() {
        Job dead = claim();
        assertThat(queue.recoverExpired(5)).isZero(); // lease still valid
        expireLease();

        assertThat(queue.recoverExpired(5)).isEqualTo(1);
        assertThat(queue.complete(dead, "late", 1, 1)).isFalse();
        Job second = claim();

        assertThat(second.fence()).isEqualTo(2);
        assertThat(second.failures()).isEqualTo(1);
        assertThat(queue.complete(dead, "late", 1, 1)).isFalse();
        assertThat(queue.complete(second, "answer", 1, 1)).isTrue();
        assertThat(db.queryForObject("SELECT result FROM jobs", String.class)).isEqualTo("answer");
    }

    @Test
    void renewingKeepsAJobFromBeingRecovered() {
        Job job = claim();
        expireLease();

        assertThat(queue.renew(job, LEASE)).isTrue();

        assertThat(queue.recoverExpired(5)).isZero();
        assertJob("RUNNING", 0);
    }

    @Test
    void aWorkerThatLostTheJobCannotChangeItInAnyWay() {
        Job old = claim();
        expireLease();
        queue.recoverExpired(5);
        claim();

        assertThat(queue.renew(old, LEASE)).isFalse();
        assertThat(queue.retryLater(old, "error", Duration.ZERO)).isFalse();
        assertThat(queue.giveUp(old, "error")).isFalse();
        assertThat(queue.release(old)).isFalse();
        assertJob("RUNNING", 1);
    }

    @Test
    void aFailedJobWaitsBeforeItCanBeClaimedAgain() {
        assertThat(queue.retryLater(claim(), "503", Duration.ofMinutes(1))).isTrue();

        assertJob("PENDING", 1);
        assertThat(queue.claim(1, LEASE)).isEmpty();
        db.update("UPDATE jobs SET run_at = run_at - interval '1 minute'");
        assertThat(claim().failures()).isEqualTo(1);
    }

    @Test
    void aJobWhoseWorkersKeepDyingEndsUpDead() {
        for (int i = 0; i < 3; i++) {
            claim();
            expireLease();
            queue.recoverExpired(3);
        }

        assertJob("DEAD", 3);
        assertThat(queue.claim(1, LEASE)).isEmpty();
    }

    @Test
    void handingBackAJobIsNotAFailure() {
        assertThat(queue.release(claim())).isTrue();

        assertJob("PENDING", 0);
        assertThat(claim().fence()).isEqualTo(2);
    }
}
