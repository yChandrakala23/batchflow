package dev.batchflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.sun.net.httpserver.HttpServer;
import dev.batchflow.provider.LlmProvider;
import dev.batchflow.provider.OpenAiCompatibleProvider;
import dev.batchflow.provider.OpenAiCompatibleProvider.Settings;
import dev.batchflow.provider.ProviderException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Runs against a small local HTTP server, so it needs neither a key nor the internet. */
class OpenAiCompatibleProviderTest {
    private final JsonMapper json = new JsonMapper();
    private HttpServer server;
    private OpenAiCompatibleProvider provider;
    private volatile int status = 200;
    private volatile String reply;
    private volatile String received;
    private volatile String authorization;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            received = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            authorization = exchange.getRequestHeaders().getFirst("Authorization");
            byte[] body = reply.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        provider = provider("test-key");
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private OpenAiCompatibleProvider provider(String key) {
        return new OpenAiCompatibleProvider(json,
                new Settings("http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "m", key),
                new BatchflowProperties(0, 100_000, 1, null, 1, null, null, Duration.ofSeconds(5), 1, null, 1, null, 1, null, null, 0));
    }

    @Test
    void sendsThePromptWithALengthLimitAndReadsTheReplyAndUsage() throws Exception {
        reply = """
                {"choices": [{"message": {"content": "hé"}}], "usage": {"prompt_tokens": 7, "completion_tokens": 3}}""";

        assertThat(provider.complete("say \"hi\"", 20)).isEqualTo(new LlmProvider.Reply("hé", 7, 3));

        JsonNode request = json.readTree(received);
        assertThat(request.path("messages").path(0).path("content").asString()).isEqualTo("say \"hi\"");
        assertThat(request.path("max_tokens").asInt()).isEqualTo(20);
        assertThat(authorization).isEqualTo("Bearer test-key");
        provider("").complete("x", 1);
        assertThat(authorization).isNull();
    }

    @Test
    void withoutUsageFiguresAssumesTheMost() throws Exception {
        reply = "{\"choices\": [{\"message\": {\"content\": \"ok\"}}]}";

        assertThat(provider.complete("abc", 20).tokens()).isEqualTo(provider.maxInputTokens("abc") + 20);
    }

    @Test
    void onlyErrorsCausedByThePromptAreFinal() {
        reply = "{}";
        for (int bad : new int[] {400, 413, 422}) assertThat(failure(bad).retryable()).as("" + bad).isFalse();
        for (int other : new int[] {401, 404, 429, 500, 503}) assertThat(failure(other).retryable()).as("" + other).isTrue();
        assertThat(failure(200)).hasMessage("Reply without text");
        reply = "<html>";
        assertThat(failure(200).retryable()).isTrue();
        server.stop(0);
        assertThat(failure(200).retryable()).isTrue();
    }

    private ProviderException failure(int status) {
        this.status = status;
        return catchThrowableOfType(ProviderException.class, () -> provider.complete("x", 1));
    }
}
