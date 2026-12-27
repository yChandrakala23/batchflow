package dev.batchflow.provider;

import dev.batchflow.BatchflowProperties;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Calls any API that offers OpenAI's chat completions format, such as Ollama on this computer. */
@Component
@ConditionalOnProperty(name = "batchflow.provider", havingValue = "openai")
@EnableConfigurationProperties(OpenAiCompatibleProvider.Settings.class)
public class OpenAiCompatibleProvider implements LlmProvider {
    @ConfigurationProperties("batchflow.openai")
    public record Settings(String baseUrl, String model, String apiKey) {}

    /** Allows for the tokens a provider adds around the prompt to mark who is speaking. */
    private static final int CHAT_FORMAT_TOKENS = 50;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final JsonMapper json;
    private final Settings settings;
    private final Duration timeout;

    public OpenAiCompatibleProvider(JsonMapper json, Settings settings, BatchflowProperties props) {
        this.json = json;
        this.settings = settings;
        this.timeout = props.providerTimeout();
    }

    @Override
    public Reply complete(String prompt, int maxOutputTokens) throws InterruptedException {
        String body = json.writeValueAsString(Map.of("model", settings.model(), "max_tokens", maxOutputTokens,
                "messages", List.of(Map.of("role", "user", "content", prompt))));
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(settings.baseUrl() + "/chat/completions"))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (settings.apiKey() != null && !settings.apiKey().isBlank()) {
            request.header("Authorization", "Bearer " + settings.apiKey());
        }
        HttpResponse<String> response;
        try {
            response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new ProviderException("Could not reach the provider: " + e, true);
        }
        int status = response.statusCode();
        if (status != 200) {
            // Only these mean that this prompt is at fault. Others, such as a wrong key (401), affect every job, so
            // they count as an outage: calls pause instead of marking the whole queue DEAD.
            boolean badPrompt = status == 400 || status == 413 || status == 422;
            throw new ProviderException("HTTP " + status, !badPrompt);
        }
        try {
            JsonNode reply = json.readTree(response.body());
            JsonNode text = reply.path("choices").path(0).path("message").path("content");
            if (!text.isString()) throw new ProviderException("Reply without text", true);
            JsonNode usage = reply.path("usage");
            // Without usage figures, assume the most the call could have used.
            return new Reply(text.asString(), usage.path("prompt_tokens").asLong(maxInputTokens(prompt)),
                    usage.path("completion_tokens").asLong(maxOutputTokens));
        } catch (JacksonException e) {
            throw new ProviderException("Reply is not valid JSON", true);
        }
    }

    @Override
    public long maxInputTokens(String prompt) {
        return LlmProvider.super.maxInputTokens(prompt) + CHAT_FORMAT_TOKENS;
    }
}
