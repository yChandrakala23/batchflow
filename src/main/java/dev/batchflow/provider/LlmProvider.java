package dev.batchflow.provider;

import java.nio.charset.StandardCharsets;

public interface LlmProvider {
    /** The answer, with the token counts the provider charged for. */
    record Reply(String text, long inputTokens, long outputTokens) {
        public long tokens() {
            return inputTokens + outputTokens;
        }
    }

    /**
     * @param maxOutputTokens the provider must stop the reply at this length
     * @throws ProviderException if the call fails
     */
    Reply complete(String prompt, int maxOutputTokens) throws InterruptedException;

    /**
     * An upper bound on the prompt's tokens; too low would let us exceed the limit. A token covers at least one
     * byte in common tokenizers, so the byte count is safe. Settling corrects the excess.
     */
    default long maxInputTokens(String prompt) {
        return prompt.getBytes(StandardCharsets.UTF_8).length;
    }
}
