package dev.batchflow.worker;

import dev.batchflow.BatchflowProperties;
import dev.batchflow.job.Job;
import dev.batchflow.job.JobQueue;
import dev.batchflow.limit.ReplyLengthPredictor;
import dev.batchflow.limit.TokenLimiter;
import dev.batchflow.provider.LlmProvider;
import dev.batchflow.provider.ProviderException;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

/**
 * Runs N workers. Each repeats: claim jobs, wait for permission to call the provider, call it, save the result.
 * In the background it renews the leases of jobs held here, and recovers jobs whose worker died anywhere.
 */
@Component
public class WorkerPool {
    private static final Logger log = LoggerFactory.getLogger(WorkerPool.class);
    private static final long IDLE_MS = 200;
    private static final long ERROR_MS = 1000;

    private final JobQueue queue;
    private final LlmProvider provider;
    private final TokenLimiter limiter;
    private final ReplyLengthPredictor predictor;
    private final ProviderBreaker breaker;
    private final Metrics metrics;
    private final BatchflowProperties props;
    private final Set<Job> held = ConcurrentHashMap.newKeySet();
    private final ExecutorService workers = Executors.newCachedThreadPool();
    private final ExecutorService calls = Executors.newCachedThreadPool();
    private final ScheduledExecutorService maintenance = Executors.newScheduledThreadPool(2);
    private volatile boolean running = true;
    private volatile int size;

    public WorkerPool(JobQueue queue, LlmProvider provider, TokenLimiter limiter, BatchflowProperties props,
            MeterRegistry registry) {
        this.queue = queue;
        this.provider = provider;
        this.limiter = limiter;
        this.predictor = new ReplyLengthPredictor(props.reservation());
        this.breaker = new ProviderBreaker(props.pauseAfterFailures(), props.providerPause());
        this.metrics = new Metrics(registry, breaker);
        this.props = props;
    }

    @EventListener(ApplicationReadyEvent.class)
    void startConfigured() {
        if (props.workers() > 0) start(props.workers());
    }

    public void start(int count) {
        size = count;
        // A third of the lease: two renewals can fail before the lease is lost.
        long everyMs = Math.max(1, props.lease().toMillis() / 3);
        maintenance.scheduleWithFixedDelay(logErrors("renew leases", this::renewLeases), everyMs, everyMs, TimeUnit.MILLISECONDS);
        maintenance.scheduleWithFixedDelay(logErrors("recover jobs", this::recoverJobs), 0, everyMs, TimeUnit.MILLISECONDS);
        for (int i = 0; i < count; i++) workers.submit(this::loop);
    }

    int size() {
        return size;
    }

    int jobsHeld() {
        return held.size();
    }

    boolean paused() {
        return breaker.waitMs() > 0;
    }

    /** Stops claiming, lets calls in progress finish, and hands back claimed jobs that were not started. */
    @PreDestroy
    public void stop() throws InterruptedException {
        running = false;
        workers.shutdown();
        if (!workers.awaitTermination(20, TimeUnit.SECONDS)) workers.shutdownNow();
        maintenance.shutdownNow(); // last, so leases are renewed while calls finish
        calls.shutdownNow();
    }

    private void loop() {
        while (running) {
            try {
                if (breaker.waitMs() > 0) { // leave the jobs for processes that can reach the provider
                    pause(breaker.waitMs());
                    continue;
                }
                List<Job> jobs = queue.claim(props.claimSize(), props.lease());
                if (jobs.isEmpty()) Thread.sleep(IDLE_MS);
                held.addAll(jobs);
                try {
                    for (Job job : jobs) {
                        if (running) process(job);
                        else queue.release(job);
                    }
                } finally {
                    // After an error, stop renewing the rest: their leases expire and they are recovered.
                    jobs.forEach(held::remove);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                log.error("Worker could not claim or save a job; retrying in {} ms", ERROR_MS, e);
                try {
                    Thread.sleep(ERROR_MS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void process(Job job) throws InterruptedException {
        String reservation = job.id() + ":" + job.fence(); // each claim makes at most one call
        long inputTokens = provider.maxInputTokens(job.prompt());
        long mostTokens = inputTokens + props.maxOutputTokens();
        boolean stillOurs;
        try {
            if (mostTokens > props.tokenLimit()) {
                throw new ProviderException("Needs up to " + mostTokens + " tokens, more than the whole limit", false);
            }
            if (!awaitPermission(job, reservation, inputTokens)) {
                if (held.remove(job)) queue.release(job); // stopping; otherwise the lease was already lost
                return;
            }
            LlmProvider.Reply reply = callProvider(job, reservation, mostTokens);
            stillOurs = queue.complete(job, reply.text(), reply.inputTokens(), reply.outputTokens());
            if (stillOurs) metrics.job("done");
        } catch (ProviderException e) {
            stillOurs = recordFailure(job, e);
        }
        held.remove(job);
        if (!stillOurs) {
            metrics.job("lost");
            log.warn("Lost the lease on job {}; outcome discarded", job.id());
        }
    }

    /**
     * Waits until the provider is up and the tokens are reserved. The lease is renewed meanwhile. All workers share
     * one limit, so a waiting worker holds nobody up.
     *
     * @return false if this pool is stopping or no longer owns the job
     */
    private boolean awaitPermission(Job job, String reservation, long inputTokens) throws InterruptedException {
        long start = System.nanoTime();
        while (running && held.contains(job)) {
            long waitMs = breaker.waitMs();
            if (waitMs == 0) {
                try {
                    waitMs = limiter.reserve(reservation,
                            inputTokens + predictor.outputTokens(job.batchId(), props.maxOutputTokens()));
                } catch (DataAccessException e) {
                    // Without Redis we cannot know what other workers use, so stop calling rather than guess.
                    log.warn("Token limiter unavailable, calls are paused: {}", e.getMessage());
                    waitMs = ERROR_MS;
                }
                if (waitMs == 0) {
                    if (breaker.tryCall()) {
                        metrics.waited(start);
                        return true;
                    }
                    updateLimiter(() -> limiter.cancel(reservation));
                    waitMs = IDLE_MS;
                }
            }
            pause(waitMs);
        }
        return false;
    }

    /** Sleeps for at most about half a second, so that stopping and freed tokens are noticed soon. */
    private static void pause(long ms) throws InterruptedException {
        Thread.sleep(Math.min(ms, 500) + ThreadLocalRandom.current().nextLong(20));
    }

    private boolean recordFailure(Job job, ProviderException e) {
        Duration delay = Backoff.delay(job.failures(), props.retryBase(), props.retryMax());
        boolean lastAttempt = job.failures() + 1 >= props.maxAttempts();
        String outcome;
        boolean stillOurs;
        if (e.retryable() && breaker.waitMs() > 0) {
            // While the provider is down every job would fail, so do not use up this one's attempts.
            outcome = "postponed";
            stillOurs = queue.postpone(job, e.getMessage(), delay);
        } else if (e.retryable() && !lastAttempt) {
            outcome = "retried";
            stillOurs = queue.retryLater(job, e.getMessage(), delay);
        } else {
            outcome = "dead";
            stillOurs = queue.giveUp(job, e.getMessage());
        }
        if (stillOurs) metrics.job(outcome);
        return stillOurs;
    }

    /** Limits how long a call may take. Without this, a call that hangs would have its lease renewed forever. */
    private LlmProvider.Reply callProvider(Job job, String reservation, long mostTokens) throws InterruptedException {
        long start = System.nanoTime();
        Future<LlmProvider.Reply> call = calls.submit(() -> provider.complete(job.prompt(), props.maxOutputTokens()));
        try {
            LlmProvider.Reply reply = call.get(props.providerTimeout().toMillis(), TimeUnit.MILLISECONDS);
            if (breaker.succeeded()) log.info("Provider is back; resuming");
            metrics.call("ok", start);
            metrics.tokens(reply);
            predictor.record(job.batchId(), reply.outputTokens());
            updateLimiter(() -> limiter.settle(reservation, reply.tokens()));
            return reply;
        } catch (TimeoutException e) {
            metrics.call("timeout", start);
            // Not settled: the provider may still be working on it, so the full reservation stays until it expires.
            throw failed(new ProviderException("No reply within " + props.providerTimeout(), true));
        } catch (ExecutionException e) {
            metrics.call("error", start);
            // The provider may have charged for a failed call, so assume it used the most it could.
            updateLimiter(() -> limiter.settle(reservation, mostTokens));
            throw failed(e.getCause() instanceof ProviderException known
                    ? known : new ProviderException("Unexpected error: " + e.getCause(), true));
        } finally {
            call.cancel(true);
        }
    }

    private ProviderException failed(ProviderException e) {
        if (!e.retryable()) breaker.succeeded(); // it answered: the request was wrong, not the provider
        else if (breaker.failed()) log.warn("Provider looks down, pausing calls for {}: {}", props.providerPause(), e.getMessage());
        return e;
    }

    /** If this fails, the reservation simply stays until it expires. That is slower, but never exceeds the limit. */
    private static void updateLimiter(Runnable update) {
        try {
            update.run();
        } catch (DataAccessException e) {
            log.warn("Could not update a token reservation; it will expire by itself: {}", e.getMessage());
        }
    }

    private void renewLeases() {
        for (Job job : held) {
            if (!queue.renew(job, props.lease())) held.remove(job);
        }
    }

    private void recoverJobs() {
        int recovered = queue.recoverExpired(props.maxAttempts());
        if (recovered > 0) {
            metrics.recovered(recovered);
            log.warn("Recovered {} jobs whose worker stopped renewing them", recovered);
        }
    }

    /** A scheduled task that throws is never run again, so errors must not escape. */
    private static Runnable logErrors(String name, Runnable task) {
        return () -> {
            try {
                task.run();
            } catch (RuntimeException e) {
                log.error("Could not {}; will try again", name, e);
            }
        };
    }
}
