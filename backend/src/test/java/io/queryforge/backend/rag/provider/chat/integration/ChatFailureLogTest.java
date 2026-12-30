package io.queryforge.backend.rag.provider.chat.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionRequest;
import io.queryforge.backend.rag.provider.chat.gateway.ChatModelGateway;
import io.queryforge.backend.rag.provider.chat.gateway.HttpChatClient;
import io.queryforge.backend.rag.provider.chat.gateway.SpringAiChatClient;
import io.queryforge.backend.rag.provider.environment.model.ChatModelSettings.Stage;
import io.queryforge.backend.rag.provider.environment.service.RuntimeEnvService;
import io.queryforge.backend.rag.provider.usage.service.LlmUsageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(OutputCaptureExtension.class)
class ChatFailureLogTest {

    private static final String KEY = "fixture+secret/key";
    private static final String MESSAGE = "Your prepayment credits are depleted.";
    private HttpServer server;
    private String baseUrl;
    private int status;
    private String body;

    @BeforeEach
    void startProvider() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                byte[] response = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopProvider() {
        server.stop(0);
    }

    @ParameterizedTest
    @CsvSource({"openai, http", "openai, spring_ai", "gemini, http", "gemini, spring_ai"})
    void logsProviderErrorWithoutKeys(String provider, String client, CapturedOutput output) {
        status = 402;
        body = """
                {"error":{"code":402,"status":"PAYMENT_REQUIRED","message":"%s
                 key fixture+secret/key or fixture%%2Bsecret%%2Fkey, sk-proj-abc123, AIzaSyOther_1,
                 see https://example.com/billing?key=url-secret"}}
                """.formatted(MESSAGE).replace("\n", "\\n").trim().replaceAll("\\\\n$", "");

        var result = gateway(client).complete(request(provider));

        assertThat(result.failure().statusCode()).isEqualTo(402);
        assertThat(output).contains("stage=REWRITE", "provider=" + provider, "model=model-1", "transport=",
                "type=HTTP_STATUS", "status=402", MESSAGE, "https://example.com/billing?***");
        assertKeysAreHidden(output);
        assertThat(output).doesNotContain("system prompt", "user prompt");
    }

    @ParameterizedTest
    @CsvSource({"openai, http", "openai, spring_ai", "gemini, http", "gemini, spring_ai"})
    void logsOnlyTheTypeOfUnexpectedErrors(String provider, String client, CapturedOutput output) {
        server.stop(0);

        var result = gateway(client).complete(request(provider));

        assertThat(result.failure().statusCode()).isNull();
        assertThat(output).contains("type=IO", "status=null", "ConnectException", "providerError=null");
        assertThat(output).doesNotContain(baseUrl);
        assertKeysAreHidden(output);
    }

    @ParameterizedTest
    @CsvSource({"openai, http", "gemini, http"})
    void cutsLongErrorsAfterHidingTheKey(String provider, String client, CapturedOutput output) {
        status = 500;
        body = "x".repeat(490) + KEY + "y".repeat(1000);

        gateway(client).complete(request(provider));

        assertThat(output).contains("providerError=" + "x".repeat(490) + "***" + "y".repeat(7))
                .doesNotContain("y".repeat(8), "fixture");
    }

    private void assertKeysAreHidden(CapturedOutput output) {
        assertThat(output).doesNotContain(KEY, "fixture%2Bsecret", "sk-proj", "AIzaSy", "url-secret");
    }

    private ChatModelGateway gateway(String client) {
        RuntimeEnvService environment = mock(RuntimeEnvService.class);
        when(environment.getOrDefault(anyString(), anyString())).thenAnswer(call ->
                switch (call.<String>getArgument(0)) {
                    case "QUERY_FORGE_LLM_CLIENT" -> client;
                    case "QUERY_FORGE_LLM_GEMINI_VERIFIED_TOP_P" -> "model-1=0.95";
                    default -> call.getArgument(1);
                });
        return new ChatModelGateway(environment, new HttpChatClient(new ObjectMapper()), new SpringAiChatClient(),
                mock(LlmUsageService.class), new SimpleMeterRegistry());
    }

    private ChatCompletionRequest request(String provider) {
        return new ChatCompletionRequest(Stage.REWRITE, provider, "model-1", baseUrl, KEY,
                "system prompt", "user prompt", 0.2d, 384, Duration.ofSeconds(5));
    }
}
