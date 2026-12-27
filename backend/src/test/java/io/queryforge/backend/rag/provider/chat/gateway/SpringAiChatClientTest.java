package io.queryforge.backend.rag.provider.chat.gateway;

import com.sun.net.httpserver.HttpServer;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionRequest;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult.FailureType;
import io.queryforge.backend.rag.provider.environment.model.ChatModelSettings.Stage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class SpringAiChatClientTest {

    private final SpringAiChatClient client = new SpringAiChatClient();
    private HttpServer server;
    private String baseUrl;

    @BeforeEach
    void startProvider() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopProvider() {
        server.stop(0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai", "gemini"})
    void reusesClientUntilConnectionSettingsChange(String provider) {
        client.complete(request(provider, "model-1", baseUrl, "key-1", 1), 0.95d);
        client.complete(request(provider, "model-2", baseUrl + "/", "key-1", 1), 0.95d);
        assertThat(cachedClients()).hasSize(1);

        client.complete(request(provider, "model-1", baseUrl, "key-2", 1), 0.95d);
        client.complete(request(provider, "model-1", baseUrl, "key-1", 2), 0.95d);
        client.complete(request(provider, "model-1", baseUrl + "/other", "key-1", 1), 0.95d);
        assertThat(cachedClients()).hasSize(4);
    }

    @Test
    void limitsCachedClientsAndHidesTheirKeys() {
        for (int index = 0; index < 10; index++) {
            client.complete(request("openai", "model", baseUrl, "secret-" + index, 1), null);
        }

        assertThat(cachedClients()).hasSize(8);
        assertThat(cachedClients().keySet().toString()).doesNotContain("secret");
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai", "gemini"})
    void rejectsInvalidConnectionSettingsWithoutSendingOrExposingTheKey(String provider) {
        for (var request : new ChatCompletionRequest[]{
                request(provider, "model", "not a url", "secret-key", 1),
                request(provider, "model", baseUrl, "secret-\n-key", 1),
                request(provider, "model", baseUrl, "secret-키", 1)
        }) {
            var result = client.complete(request, 0.95d);

            assertThat(result.httpCalls()).isZero();
            assertThat(result.failure().type()).isEqualTo(FailureType.CONFIGURATION);
            assertThat(result.failure().cause()).isNotNull();
            assertThat(result.failure().cause().toString()).doesNotContain("secret");
        }
        assertThat(cachedClients()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai", "gemini"})
    void providerErrorDoesNotExposeTheKey(String provider) {
        var result = client.complete(request(provider, "model", baseUrl, "secret-key", 1), 0.95d);

        assertThat(result.failure().type()).isEqualTo(FailureType.HTTP_STATUS);
        for (Throwable cause = result.failure().cause(); cause != null; cause = cause.getCause()) {
            assertThat(cause.toString()).doesNotContain("secret");
        }
    }

    private Map<?, ?> cachedClients() {
        return (Map<?, ?>) ReflectionTestUtils.getField(client, "clients");
    }

    private ChatCompletionRequest request(
            String provider, String model, String baseUrl, String apiKey, int timeoutSeconds
    ) {
        return new ChatCompletionRequest(Stage.ANSWER, provider, model, baseUrl, apiKey, "system", "user",
                0.1d, 384, Duration.ofSeconds(timeoutSeconds));
    }
}
