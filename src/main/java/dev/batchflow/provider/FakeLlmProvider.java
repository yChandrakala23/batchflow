package dev.batchflow.provider;

import dev.batchflow.BatchflowProperties;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Stands in for a paid AI API: waits, sometimes fails, otherwise echoes and charges for a random reply length. */
@Component
@ConditionalOnProperty(name = "batchflow.provider", havingValue = "fake")
public class FakeLlmProvider implements LlmProvider {
    private static final Logger log = LoggerFactory.getLogger(FakeLlmProvider.class);

    private final long latencyMs;
    private final double failureRate;

    public FakeLlmProvider(BatchflowProperties props) {
        this.latencyMs = props.fakeProviderLatency().toMillis();
        this.failureRate = props.fakeProviderFailureRate();
    }

    @Override
    public Reply complete(String prompt, int maxOutputTokens) throws InterruptedException {
        Thread.sleep(latencyMs);
        if (ThreadLocalRandom.current().nextDouble() < failureRate) {
            throw new ProviderException("503 simulated outage", true);
        }
        Reply reply = new Reply("echo: " + prompt, prompt.length() / 4 + 1,
                ThreadLocalRandom.current().nextInt(1, maxOutputTokens + 1));
        log.debug("charged tokens={}", reply.tokens());
        return reply;
    }
}
