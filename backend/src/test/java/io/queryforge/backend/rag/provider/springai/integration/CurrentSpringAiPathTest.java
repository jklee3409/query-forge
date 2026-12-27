package io.queryforge.backend.rag.provider.springai.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.queryforge.backend.rag.chat.answer.service.ChatAnswerService;
import io.queryforge.backend.rag.provider.environment.service.RuntimeEnvService;
import io.queryforge.backend.rag.provider.springai.gateway.SpringAiChatGateway;
import io.queryforge.backend.rag.retrieval.agentic.planning.dto.AgenticPlanningDtos.AgenticQueryPlan;
import io.queryforge.backend.rag.retrieval.agentic.planning.service.AgenticQueryPlannerService;
import io.queryforge.backend.rag.retrieval.rewrite.dto.RewriteDtos.CandidateGeneration;
import io.queryforge.backend.rag.retrieval.rewrite.dto.RewriteDtos.CandidateTemplate;
import io.queryforge.backend.rag.retrieval.rewrite.service.RewriteCandidateService;
import io.queryforge.backend.rag.runtime.configuration.dto.ChatConfigDtos.ChatRuntimeConfigResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.model.chat.client.autoconfigure.ChatClientAutoConfiguration;
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.UnsatisfiedDependencyException;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Records the Spring AI path as it behaves today; expectations change when 04-B replaces that path.
 */
class CurrentSpringAiPathTest {

    private static final String RAW_QUERY = "How does {Order} work?";
    private static final String SPRING_AI = "spring_ai";
    private static final String HTTP = "http";
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<CapturedRequest> requests = new CopyOnWriteArrayList<>();

    @TempDir
    Path promptRoot;
    private HttpServer server;
    private String root;

    @AfterEach
    void stopProvider() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void missingChatModelThrowsBeforeDirectRequest() throws Exception {
        var environment = provider(200, "{\"answer\":\"Ordered filters\"}");

        new ApplicationContextRunner()
                .withPropertyValues("spring.ai.model.chat=none")
                .withConfiguration(AutoConfigurations.of(
                        OpenAiChatAutoConfiguration.class, ChatClientAutoConfiguration.class))
                .run(context -> {
                    var gateway = new SpringAiChatGateway(
                            context.getBeanProvider(ChatClient.Builder.class), environment);
                    var service = new ChatAnswerService(mapper, environment, gateway);

                    assertThatThrownBy(() -> gateway.completeJson("openai", "system", "user"))
                            .isInstanceOf(UnsatisfiedDependencyException.class);
                    assertThatThrownBy(() -> service.generateAnswer(RAW_QUERY, RAW_QUERY, "Spring", List.of()))
                            .isInstanceOf(UnsatisfiedDependencyException.class);
                });

        assertThat(requests).isEmpty();
    }

    @Test
    void baseUrlWithoutVersionFailsBeforeDirectRequest() throws Exception {
        var environment = provider(200, "{\"answer\":\"Ordered filters\"}");
        var service = new ChatAnswerService(mapper, environment, gateway(environment, root));

        var answer = service.generateAnswer(RAW_QUERY, RAW_QUERY, "Spring", List.of());

        assertThat(answer.answerText()).isEqualTo("Ordered filters");
        assertThat(requests).extracting(CapturedRequest::client).containsExactly(SPRING_AI, HTTP);
        assertThat(requests).extracting(CapturedRequest::path)
                .containsExactly("/chat/completions", "/v1/chat/completions");
    }

    @Test
    void rewriteUsesChatModelDefaultsInsteadOfStageSettings() throws Exception {
        var generation = rewrite(provider(200, """
                {"candidates":[{"query":"Order filter chain","label":"expanded"}]}
                """));

        assertThat(generation.candidates()).containsExactly(new CandidateTemplate("expanded", "Order filter chain"));
        assertThat(generation.diagnostics().provider()).isEqualTo(SPRING_AI);
        assertCommonModelRequest();
    }

    @Test
    void plannerUsesChatModelDefaultsButReportsStageModel() throws Exception {
        var plan = plan(provider(200, """
                {"subqueries":[{"query":"Order filter chain"}]}
                """));

        assertThat(plan.fallbackApplied()).isFalse();
        assertThat(plan.plannerModel()).isEqualTo("planner-model");
        assertCommonModelRequest();
    }

    @Test
    void rewriteSendsFiveRequestsButRecordsTwoAttemptsOn503() throws Exception {
        var generation = rewrite(provider(503, "unavailable"));

        assertThat(requests).extracting(CapturedRequest::client)
                .containsExactly(SPRING_AI, SPRING_AI, SPRING_AI, SPRING_AI, HTTP);
        assertRewriteFallbackAfterTwoAttempts(generation);
    }

    @Test
    void answerRejectsInvalidJsonWithoutDirectRequest() throws Exception {
        var environment = provider(200, "not JSON");
        var service = new ChatAnswerService(mapper, environment, gateway(environment, root + "/v1"));

        assertThatThrownBy(() -> service.generateAnswer(RAW_QUERY, RAW_QUERY, "Spring", List.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("chat answer generation returned invalid json");
        assertThat(requests).extracting(CapturedRequest::client).containsExactly(SPRING_AI);
    }

    @Test
    void rewriteRepeatsInvalidJsonRequestOverDirectHttp() throws Exception {
        var generation = rewrite(provider(200, "not JSON"));

        assertThat(requests).extracting(CapturedRequest::client).containsExactly(SPRING_AI, HTTP);
        assertRewriteFallbackAfterTwoAttempts(generation);
    }

    @Test
    void plannerRepeatsInvalidJsonRequestOverDirectHttp() throws Exception {
        var plan = plan(provider(200, "not JSON"));

        assertThat(plan.fallbackApplied()).isTrue();
        assertThat(requests).extracting(CapturedRequest::client).containsExactly(SPRING_AI, HTTP);
    }

    private CandidateGeneration rewrite(RuntimeEnvService environment) throws IOException {
        Path rewriteDirectory = Files.createDirectory(promptRoot.resolve("rewrite"));
        Files.writeString(rewriteDirectory.resolve("selective_rewrite_v3.md"), "Return JSON candidates");
        return new RewriteCandidateService(mapper, environment, gateway(environment, root + "/v1"))
                .buildObservedCandidates(RAW_QUERY, mapper.createObjectNode(), List.of(), 1,
                        "compact_anchor", false, mapper.createObjectNode());
    }

    private AgenticQueryPlan plan(RuntimeEnvService environment) {
        return new AgenticQueryPlannerService(mapper, environment, gateway(environment, root + "/v1"))
                .plan(RAW_QUERY, mock(ChatRuntimeConfigResponse.class), mapper.createObjectNode(), List.of(), 2);
    }

    private void assertCommonModelRequest() throws IOException {
        assertThat(requests).extracting(CapturedRequest::client).containsExactly(SPRING_AI);
        JsonNode payload = mapper.readTree(requests.getFirst().body());
        assertThat(payload.path("model").asText()).isEqualTo("answer-model");
        assertThat(payload.path("temperature").asDouble()).isEqualTo(0.1);
    }

    private void assertRewriteFallbackAfterTwoAttempts(CandidateGeneration generation) {
        assertThat(generation.candidates()).containsExactly(new CandidateTemplate("explicit_standalone", RAW_QUERY));
        assertThat(generation.diagnostics().succeeded()).isFalse();
        assertThat(generation.diagnostics().attemptCount()).isEqualTo(2);
        assertThat(generation.diagnostics().provider()).isEqualTo("openai");
    }

    private SpringAiChatGateway gateway(RuntimeEnvService environment, String baseUrl) {
        var chatModel = OpenAiChatModel.builder().options(OpenAiChatOptions.builder()
                .baseUrl(baseUrl).apiKey("fixture-key").model("answer-model").temperature(0.1).maxTokens(384)
                .responseFormat(OpenAiChatModel.ResponseFormat.builder()
                        .type(OpenAiChatModel.ResponseFormat.Type.JSON_OBJECT).build())
                .build()).build();
        var beans = new StaticListableBeanFactory(Map.of("chatClientBuilder", ChatClient.builder(chatModel)));
        return new SpringAiChatGateway(beans.getBeanProvider(ChatClient.Builder.class), environment);
    }

    private RuntimeEnvService provider(int status, String content) throws IOException {
        var envelope = mapper.createObjectNode();
        envelope.put("id", "completion-1").put("object", "chat.completion").put("created", 1)
                .put("model", "response-model");
        envelope.putArray("choices").addObject().put("index", 0).put("finish_reason", "stop")
                .putObject("message").put("role", "assistant").put("content", content);
        byte[] response = mapper.writeValueAsBytes(envelope);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> capture(exchange, 404, new byte[]{'{', '}'}));
        server.createContext("/v1/chat/completions", exchange -> capture(exchange, status, response));
        server.start();
        root = "http://127.0.0.1:" + server.getAddress().getPort();

        var values = Map.of(
                "QUERY_FORGE_LLM_PROVIDER", "openai",
                "QUERY_FORGE_LLM_MODEL", "answer-model",
                "QUERY_FORGE_LLM_REWRITE_MODEL", "rewrite-model",
                "QUERY_FORGE_LLM_PLANNER_MODEL", "planner-model",
                "QUERY_FORGE_OPENAI_BASE_URL", root + "/v1",
                "OPENAI_API_KEY", "fixture-key",
                "PROMPT_ROOT", promptRoot.toString()
        );
        var environment = mock(RuntimeEnvService.class);
        when(environment.getOrDefault(anyString(), anyString())).thenAnswer(invocation ->
                values.getOrDefault(invocation.getArgument(0), invocation.getArgument(1)));
        when(environment.get(anyString())).thenAnswer(invocation -> values.get(invocation.getArgument(0)));
        return environment;
    }

    private void capture(HttpExchange exchange, int status, byte[] response) throws IOException {
        try (exchange) {
            var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String userAgent = exchange.getRequestHeaders().getFirst("User-Agent");
            requests.add(new CapturedRequest(userAgent.startsWith("Java-http-client") ? HTTP : SPRING_AI,
                    exchange.getRequestURI().getPath(), body));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, response.length);
            exchange.getResponseBody().write(response);
        }
    }

    private record CapturedRequest(String client, String path, String body) {
    }
}
