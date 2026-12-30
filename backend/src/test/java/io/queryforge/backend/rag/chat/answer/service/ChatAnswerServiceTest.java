package io.queryforge.backend.rag.chat.answer.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.queryforge.backend.rag.chat.answer.dto.ChatAnswerDtos;
import io.queryforge.backend.rag.chat.answer.exception.GeminiServiceUnavailableException;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionRequest;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult;
import io.queryforge.backend.rag.provider.chat.dto.ChatTransport;
import io.queryforge.backend.rag.provider.chat.gateway.ChatModelGateway;
import io.queryforge.backend.rag.provider.chat.gateway.HttpChatClient;
import io.queryforge.backend.rag.provider.chat.gateway.SpringAiChatClient;
import io.queryforge.backend.rag.provider.environment.service.RuntimeEnvService;
import io.queryforge.backend.rag.provider.usage.service.LlmUsageService;
import io.queryforge.backend.rag.retrieval.candidate.model.RetrievalDoc;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ChatAnswerServiceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Mock
    private RuntimeEnvService runtimeEnvService;
    @Mock
    private ChatModelGateway chatModelGateway;

    @Test
    void openAiAnswerKeepsOnlyRetrievedCitationIds() {
        when(runtimeEnvService.getOrDefault("QUERY_FORGE_LLM_PROVIDER", "gemini")).thenReturn("openai");
        when(runtimeEnvService.getOrDefault("QUERY_FORGE_LLM_MODEL", "gpt-4o-mini")).thenReturn("gpt-test");
        when(runtimeEnvService.getOrDefault("QUERY_FORGE_OPENAI_BASE_URL", "https://api.openai.com/v1"))
                .thenReturn("https://api.openai.com/v1");
        when(runtimeEnvService.getOrDefault("QUERY_FORGE_LLM_MAX_OUTPUT_TOKENS", "384")).thenReturn("384");
        when(runtimeEnvService.getOrDefault("OPENAI_API_KEY", "")).thenReturn("test-key");
        when(chatModelGateway.complete(any(ChatCompletionRequest.class))).thenReturn(new ChatCompletionResult("""
                {
                  "answer": "Gateway answer",
                  "used_document_ids": ["doc-1", "not-allowed"],
                  "used_chunk_ids": ["chunk-1", "not-allowed"]
                }
                """, "gpt-test", ChatTransport.HTTP, 1, null));
        ChatAnswerService service = new ChatAnswerService(objectMapper, runtimeEnvService, chatModelGateway);

        ChatAnswerDtos.GeneratedAnswer answer = service.generateAnswer(
                "How does FilterChainProxy work?",
                "How does FilterChainProxy work?",
                "Spring",
                docs()
        );

        assertThat(answer.answerText()).isEqualTo("Gateway answer");
        assertThat(answer.modelName()).isEqualTo("gpt-test");
        assertThat(answer.citedDocumentIds()).containsExactly("doc-1");
        assertThat(answer.citedChunkIds()).containsExactly("chunk-1");
    }

    @Test
    void geminiAnswerRetriesOnceWhenFirstRequestReturnsServiceUnavailable() throws Exception {
        AtomicInteger requestCount = new AtomicInteger();
        HttpServer server = geminiServer(exchange -> {
            int attempt = requestCount.incrementAndGet();
            if (attempt == 1) {
                send(exchange, 503, "{\"error\":{\"status\":\"UNAVAILABLE\"}}");
                return;
            }
            send(exchange, 200, geminiAnswerBody("retry ok"));
        });
        try {
            configureGemini(server);
            ChatAnswerService service = geminiAnswerService();

            ChatAnswerDtos.GeneratedAnswer answer = service.generateAnswer(
                    "스프링 필터 순서",
                    "스프링 필터 순서",
                    "Spring",
                    docs()
            );

            assertThat(answer.answerText()).isEqualTo("retry ok");
            assertThat(answer.citedDocumentIds()).containsExactly("doc-1");
            assertThat(answer.citedChunkIds()).containsExactly("chunk-1");
            assertThat(requestCount).hasValue(2);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void geminiAnswerThrowsServiceUnavailableAfterRetryAlsoFails() throws Exception {
        AtomicInteger requestCount = new AtomicInteger();
        HttpServer server = geminiServer(exchange -> {
            requestCount.incrementAndGet();
            send(exchange, 503, "{\"error\":{\"status\":\"UNAVAILABLE\"}}");
        });
        try {
            configureGemini(server);
            ChatAnswerService service = geminiAnswerService();

            assertThatThrownBy(() -> service.generateAnswer(
                    "스프링 필터 순서",
                    "스프링 필터 순서",
                    "Spring",
                    docs()
            ))
                    .isInstanceOf(GeminiServiceUnavailableException.class)
                    .satisfies(exception -> {
                        GeminiServiceUnavailableException unavailable = (GeminiServiceUnavailableException) exception;
                        assertThat(unavailable.modelName()).isEqualTo("gemini-test-model");
                        assertThat(unavailable.statusCode()).isEqualTo(503);
                        assertThat(unavailable.attempts()).isEqualTo(2);
                    });
            assertThat(requestCount).hasValue(2);
        } finally {
            server.stop(0);
        }
    }

    private ChatAnswerService geminiAnswerService() {
        return new ChatAnswerService(objectMapper, runtimeEnvService,
                new ChatModelGateway(runtimeEnvService, new HttpChatClient(objectMapper), new SpringAiChatClient(),
                        mock(LlmUsageService.class), new SimpleMeterRegistry()));
    }

    private void configureGemini(HttpServer server) {
        String baseUrl = "http://localhost:" + server.getAddress().getPort();
        when(runtimeEnvService.getOrDefault("QUERY_FORGE_LLM_PROVIDER", "gemini")).thenReturn("gemini");
        when(runtimeEnvService.get("QUERY_FORGE_GEMINI_API_KEY")).thenReturn("test-key");
        when(runtimeEnvService.getOrDefault("QUERY_FORGE_LLM_MODEL", "gemini-2.5-flash-lite"))
                .thenReturn("gemini-test-model");
        when(runtimeEnvService.getOrDefault("QUERY_FORGE_GEMINI_BASE_URL", "https://generativelanguage.googleapis.com"))
                .thenReturn(baseUrl);
        when(runtimeEnvService.getOrDefault("QUERY_FORGE_LLM_MAX_OUTPUT_TOKENS", "384")).thenReturn("384");
        when(runtimeEnvService.getOrDefault("QUERY_FORGE_LLM_ANSWER_CLIENT", "")).thenReturn("");
        when(runtimeEnvService.getOrDefault("QUERY_FORGE_LLM_CLIENT", "")).thenReturn("http");
    }

    private HttpServer geminiServer(ExchangeHandler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/", handler::handle);
        server.start();
        return server;
    }

    private String geminiAnswerBody(String answer) {
        String answerJson = """
                {"answer":"%s","used_document_ids":["doc-1"],"used_chunk_ids":["chunk-1"]}
                """.formatted(answer).trim().replace("\"", "\\\"");
        return """
                {
                  "candidates": [
                    {
                      "content": {
                        "parts": [
                          {"text": "%s"}
                        ]
                      }
                    }
                  ]
                }
                """.formatted(answerJson);
    }

    private List<RetrievalDoc> docs() {
        return List.of(new RetrievalDoc(
                "doc-1",
                "chunk-1",
                "Spring Security filter chain reference",
                0.9d
        ));
    }

    private void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream outputStream = exchange.getResponseBody()) {
            outputStream.write(bytes);
        }
    }

    @FunctionalInterface
    private interface ExchangeHandler {
        void handle(HttpExchange exchange) throws IOException;
    }
}
