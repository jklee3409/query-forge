package io.queryforge.backend.rag.provider.springai.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.queryforge.backend.rag.chat.answer.exception.AnswerGenerationException;
import io.queryforge.backend.rag.chat.answer.service.ChatAnswerService;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionRequest;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult;
import io.queryforge.backend.rag.provider.chat.dto.ChatTransport;
import io.queryforge.backend.rag.provider.chat.gateway.ChatModelGateway;
import io.queryforge.backend.rag.provider.chat.gateway.HttpChatClient;
import io.queryforge.backend.rag.provider.chat.gateway.SpringAiChatClient;
import io.queryforge.backend.rag.provider.environment.model.RewriteModelSelection;
import io.queryforge.backend.rag.provider.environment.service.RuntimeEnvService;
import io.queryforge.backend.rag.provider.usage.service.LlmUsageService;
import io.queryforge.backend.rag.retrieval.agentic.planning.service.AgenticQueryPlannerService;
import io.queryforge.backend.rag.retrieval.candidate.model.RetrievalDoc;
import io.queryforge.backend.rag.retrieval.rewrite.dto.RewriteDtos.CandidateTemplate;
import io.queryforge.backend.rag.retrieval.rewrite.dto.RewriteDtos.GenerationDiagnostics;
import io.queryforge.backend.rag.retrieval.rewrite.prompt.RewritePrompt;
import io.queryforge.backend.rag.retrieval.rewrite.service.RewriteCandidateService;
import io.queryforge.backend.rag.runtime.configuration.dto.ChatConfigDtos.ChatRuntimeConfigResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.when;

class ProviderRequestContractTest {

    private static final String RAW_QUERY = "How does {Order} work?";
    private static final String REWRITE_PROMPT = "selective_rewrite_detailed_intent_v1.md";
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<CapturedRequest> requests = new CopyOnWriteArrayList<>();

    @TempDir
    Path promptRoot;
    private HttpServer server;
    private CountDownLatch responseGate = new CountDownLatch(0);

    @AfterEach
    void stopProvider() {
        responseGate.countDown();
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void rewriteSendsOpenAiRequestWithStageModel() throws Exception {
        var environment = provider(200, """
                {"candidates":[{"query":"Order filter chain","label":"expanded"}]}
                """);
        String systemPrompt = "Rewrite this query and return JSON {\"candidates\": []}.\n";
        Path rewriteDirectory = Files.createDirectory(promptRoot.resolve("rewrite"));
        Files.writeString(rewriteDirectory.resolve("selective_rewrite_detailed_intent_v1.md"), systemPrompt);
        var service = rewriteService(environment);

        var candidates = service.buildCandidates(RAW_QUERY, mapper.readTree("""
                {"previous_user_question":"How do filters work?"}
                """), List.of(), 1, "detailed_intent", true, mapper.createObjectNode());

        assertThat(candidates).containsExactly(new CandidateTemplate("expanded", "Order filter chain"));
        JsonNode payload = openAiRequest("rewrite-model", 0.2);
        assertThat(payload.at("/messages/0/content").asText()).isEqualTo(systemPrompt);
        JsonNode userMessage = userMessage(payload);
        assertThat(userMessage.path("raw_query").asText()).isEqualTo(RAW_QUERY);
        assertThat(userMessage.at("/session_context/previous_user_question").asText())
                .isEqualTo("How do filters work?");
        assertThat(userMessage.path("rewrite_query_profile").asText()).isEqualTo("detailed_intent");
        assertThat(userMessage.at("/candidate_policy/anchor_hints_allowed").asBoolean()).isTrue();
    }

    @Test
    void explicitRewriteModelUsesItsProviderAndServerCredentials() throws Exception {
        var environment = provider(200, """
                {"candidates":[{"query":"Order filter chain","label":"expanded"}]}
                """);
        when(environment.get("QUERY_FORGE_LLM_PROVIDER")).thenReturn("gemini");
        when(environment.get("QUERY_FORGE_LLM_REWRITE_API_KEY")).thenReturn("gemini-only-key");
        Path rewriteDirectory = Files.createDirectory(promptRoot.resolve("rewrite"));
        Files.writeString(rewriteDirectory.resolve("selective_rewrite_detailed_intent_v1.md"), "Return JSON candidates");
        var service = rewriteService(environment);

        var generation = service.buildObservedCandidates(
                RAW_QUERY, mapper.createObjectNode(), List.of(), 1, "detailed_intent", false, mapper.createObjectNode(),
                new RewriteModelSelection("openai", "gpt-4.1-mini")
        );

        assertThat(generation.candidates()).containsExactly(new CandidateTemplate("expanded", "Order filter chain"));
        assertThat(generation.diagnostics().provider()).isEqualTo("openai");
        assertThat(generation.diagnostics().model()).isEqualTo("gpt-4.1-mini");
        assertThat(generation.diagnostics().attemptCount()).isEqualTo(1);
        openAiRequest("gpt-4.1-mini", 0.2);
    }

    @Test
    void plannerUsesStageModelAndReturnsOriginalQueryAfterOne503() throws Exception {
        var service = plannerService(provider(503, "unavailable"));

        var plan = service.plan(RAW_QUERY, plannerConfig(), mapper.createObjectNode(), List.of(), 2);

        assertThat(plan.fallbackApplied()).isTrue();
        assertThat(plan.subqueries()).hasSize(1);
        assertThat(plan.subqueries().getFirst().query()).isEqualTo(RAW_QUERY);
        JsonNode payload = openAiRequest("planner-model", 0.1);
        assertThat(payload.at("/messages/0/content").asText()).contains("query-planning stage", "subqueries");
        JsonNode userMessage = userMessage(payload);
        assertThat(userMessage.path("domain_key").asText()).isEqualTo("spring");
        assertThat(userMessage.path("technical_domain").asText()).isEqualTo("Spring");
        assertThat(userMessage.path("max_subqueries").asInt()).isEqualTo(2);
    }

    @Test
    void answerUsesCommonModelAndPreservesContextOrder() throws Exception {
        var service = answerService(provider(200, """
                {"answer":"Ordered filters","used_chunk_ids":["chunk-2","unknown"]}
                """));

        var answer = service.generateAnswer(RAW_QUERY, "Order filter chain", "Spring", List.of(
                new RetrievalDoc("doc-1", "chunk-1", "First {Order}", 0.8),
                new RetrievalDoc("doc-2", "chunk-2", "Second", 0.7)
        ));

        assertThat(answer.answerText()).isEqualTo("Ordered filters");
        assertThat(answer.modelName()).isEqualTo("answer-model");
        assertThat(answer.citedChunkIds()).containsExactly("chunk-2");
        JsonNode payload = openAiRequest("answer-model", 0.1);
        assertThat(payload.at("/messages/0/content").asText()).contains("answer-generation stage", "used_chunk_ids");
        JsonNode userMessage = userMessage(payload);
        assertThat(userMessage.path("final_query").asText()).isEqualTo("Order filter chain");
        assertThat(userMessage.at("/context_chunks/0/chunk_id").asText()).isEqualTo("chunk-1");
        assertThat(userMessage.at("/context_chunks/0/chunk_text").asText()).isEqualTo("First {Order}");
        assertThat(userMessage.at("/context_chunks/1/chunk_id").asText()).isEqualTo("chunk-2");
    }

    @Test
    void answerReportsOpenAi503WithoutRetry() throws Exception {
        var service = answerService(provider(503, "unavailable"));

        assertThatThrownBy(() -> service.generateAnswer(RAW_QUERY, RAW_QUERY, "Spring", List.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("chat answer generation failed with status: 503");
        openAiRequest("answer-model", 0.1);
    }

    @Test
    void rewriteSendsGeminiRequestWithStageModel() throws Exception {
        String systemPrompt = writeRewritePrompt();
        var service = rewriteService(provider("gemini", 200, geminiBody("""
                {"candidates":[{"query":"Order filter chain","label":"expanded"}]}
                """)));

        var generation = service.buildObservedCandidates(RAW_QUERY, mapper.createObjectNode(), List.of(), 1,
                "detailed_intent", false, mapper.createObjectNode());

        assertThat(generation.candidates()).containsExactly(new CandidateTemplate("expanded", "Order filter chain"));
        assertDiagnostics(generation.diagnostics(), new GenerationDiagnostics(
                true, true, false, 1, REWRITE_PROMPT, "gemini", "rewrite-model", ChatTransport.HTTP, null,
                null, null, 0));
        JsonNode payload = geminiRequest("rewrite-model", 0.2);
        assertThat(payload.at("/systemInstruction/parts/0/text").asText()).isEqualTo(systemPrompt);
        assertThat(geminiUserMessage(payload).path("raw_query").asText()).isEqualTo(RAW_QUERY);
    }

    @Test
    void plannerSendsGeminiRequestWithStageModel() throws Exception {
        var service = plannerService(provider("gemini", 200, geminiBody("""
                {"subqueries":[{"query":"Order filter chain","intent":"ordering","weight":0.8}]}
                """)));

        var plan = service.plan(RAW_QUERY, plannerConfig(), mapper.createObjectNode(), List.of(), 2);

        assertThat(plan.fallbackApplied()).isFalse();
        assertThat(plan.plannerModel()).isEqualTo("planner-model");
        assertThat(plan.metadata().path("planner_provider").asText()).isEqualTo("gemini");
        assertThat(plan.subqueries()).extracting("query").containsExactly("Order filter chain");
        JsonNode payload = geminiRequest("planner-model", 0.1);
        assertThat(payload.at("/systemInstruction/parts/0/text").asText())
                .contains("query-planning stage", "subqueries");
        assertThat(geminiUserMessage(payload).path("raw_query").asText()).isEqualTo(RAW_QUERY);
    }

    @Test
    void answerSendsGeminiRequestWithCommonModel() throws Exception {
        var service = answerService(provider("gemini", 200, geminiBody("""
                {"answer":"Ordered filters","used_chunk_ids":["chunk-1"]}
                """)));

        var answer = service.generateAnswer(RAW_QUERY, "Order filter chain", "Spring",
                List.of(new RetrievalDoc("doc-1", "chunk-1", "First {Order}", 0.8)));

        assertThat(answer.answerText()).isEqualTo("Ordered filters");
        assertThat(answer.modelName()).isEqualTo("answer-model");
        JsonNode payload = geminiRequest("answer-model", 0.1);
        assertThat(payload.at("/systemInstruction/parts/0/text").asText())
                .contains("answer-generation stage", "used_chunk_ids");
        JsonNode userMessage = geminiUserMessage(payload);
        assertThat(userMessage.path("final_query").asText()).isEqualTo("Order filter chain");
        assertThat(userMessage.at("/context_chunks/0/chunk_text").asText()).isEqualTo("First {Order}");
    }

    @ParameterizedTest
    @MethodSource("providerFailures")
    void rewriteReturnsHeuristicCandidateAfterProviderFailure(String provider, Failure failure) throws Exception {
        writeRewritePrompt();
        var service = rewriteService(failingProvider(provider, failure));

        var generation = service.buildObservedCandidates(RAW_QUERY, mapper.createObjectNode(), List.of(), 1,
                "detailed_intent", false, mapper.createObjectNode());

        assertThat(generation.candidates()).containsExactly(new CandidateTemplate("explicit_standalone", RAW_QUERY));
        assertDiagnostics(generation.diagnostics(), failure == Failure.MISSING_KEY
                ? new GenerationDiagnostics(false, false, true, 0, REWRITE_PROMPT, null, null, null,
                "provider_unavailable", "CONFIGURATION", null, 0)
                : new GenerationDiagnostics(true, false, true, 1, REWRITE_PROMPT, provider, "rewrite-model",
                ChatTransport.HTTP, "provider_response_unusable", failure.type(), failure.statusCode(), 0));
        assertThat(requests).hasSize(failure.expectedCalls());
    }

    @ParameterizedTest
    @MethodSource("plannerFailures")
    void plannerReturnsOriginalQueryAfterProviderFailure(String provider, Failure failure) throws Exception {
        var service = plannerService(failingProvider(provider, failure));

        var plan = service.plan(RAW_QUERY, plannerConfig(), mapper.createObjectNode(), List.of(), 2);

        assertThat(plan.fallbackApplied()).isTrue();
        assertThat(plan.plannerModel()).isEqualTo("fallback-original-query");
        assertThat(plan.subqueries()).extracting("query").containsExactly(RAW_QUERY);
        if (failure != Failure.INVALID_JSON) {
            assertThat(plan.metadata().path("failure_type").asText()).isEqualTo(failure.type());
            assertThat(plan.metadata().path("failure_status_code")).isEqualTo(mapper.valueToTree(failure.statusCode()));
        }
        assertThat(requests).hasSize(failure.expectedCalls());
    }

    @ParameterizedTest
    @CsvSource({
            "openai, UNAUTHORIZED, chat answer generation failed with status: 401",
            "openai, RATE_LIMITED, chat answer generation failed with status: 429",
            "openai, EMPTY_CONTENT, chat answer generation returned empty content",
            "openai, NO_RESULT, chat answer generation returned no choices",
            "openai, INVALID_JSON, chat answer generation returned invalid json",
            "openai, MALFORMED_BODY, chat answer generation failed",
            "openai, MISSING_KEY, chat answer generation is not configured: missing OpenAI API key",
            "gemini, UNAUTHORIZED, chat answer generation failed with status: 401",
            "gemini, RATE_LIMITED, chat answer generation failed with status: 429",
            "gemini, EMPTY_CONTENT, chat answer generation returned empty content",
            "gemini, NO_RESULT, chat answer generation returned empty content",
            "gemini, INVALID_JSON, chat answer generation returned invalid json",
            "gemini, MALFORMED_BODY, chat answer generation failed",
            "gemini, MISSING_KEY, chat answer generation is not configured: missing Gemini API key"
    })
    void answerReportsProviderFailureWithoutRetry(String provider, Failure failure, String message) throws Exception {
        var service = answerService(failingProvider(provider, failure));

        assertThatThrownBy(() -> service.generateAnswer(RAW_QUERY, RAW_QUERY, "Spring", List.of()))
                .isExactlyInstanceOf(failure == Failure.MISSING_KEY
                        ? IllegalStateException.class : AnswerGenerationException.class)
                .hasMessage(message);
        assertThat(requests).hasSize(failure.expectedCalls());
    }

    @ParameterizedTest
    @CsvSource({
            "QUERY_FORGE_LLM_REWRITE_CLIENT, spring-ai",
            "QUERY_FORGE_LLM_REWRITE_CLIENT, htp"
    })
    void rewriteReportsUnsupportedClientForDefaultAndExplicitModels(String key, String client) throws Exception {
        writeRewritePrompt();
        var service = rewriteService(providerWithClient(key, client));

        for (var selection : Arrays.asList(null, new RewriteModelSelection("openai", "gpt-4.1-mini"))) {
            assertThatThrownBy(() -> service.buildObservedCandidates(RAW_QUERY, mapper.createObjectNode(), List.of(), 1,
                    "detailed_intent", false, mapper.createObjectNode(), selection))
                    .isExactlyInstanceOf(IllegalStateException.class)
                    .hasMessage(key + "=" + client + " is not a supported chat client; use http or spring_ai");
        }
        assertThat(requests).isEmpty();
    }

    @Test
    void rewriteReportsUnsupportedClientWhenPromptFileIsMissing() throws Exception {
        var environment = providerWithClient("QUERY_FORGE_LLM_REWRITE_CLIENT", "htp");

        // The prompt lookup also searches the repository's own prompts, so an empty prompt root is not enough.
        try (var ignored = mockConstruction(RewritePrompt.class, (prompt, context) ->
                when(prompt.resolveAsset(anyString())).thenReturn(Optional.empty()))) {
            var service = rewriteService(environment);

            assertThatThrownBy(() -> service.buildCandidates(RAW_QUERY, mapper.createObjectNode(), List.of(), 1,
                    "detailed_intent", false, mapper.createObjectNode()))
                    .isExactlyInstanceOf(IllegalStateException.class)
                    .hasMessage("QUERY_FORGE_LLM_REWRITE_CLIENT=htp is not a supported chat client; use http or spring_ai");
        }
        assertThat(requests).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({
            "QUERY_FORGE_LLM_PLANNER_CLIENT, spring-ai",
            "QUERY_FORGE_LLM_PLANNER_CLIENT, htp"
    })
    void plannerReportsUnsupportedClientInsteadOfFallingBack(String key, String client) throws Exception {
        var service = plannerService(providerWithClient(key, client));

        assertThatThrownBy(() -> service.plan(RAW_QUERY, plannerConfig(), mapper.createObjectNode(), List.of(), 2))
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessage(key + "=" + client + " is not a supported chat client; use http or spring_ai");
        assertThat(requests).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({
            "QUERY_FORGE_LLM_ANSWER_CLIENT, spring-ai",
            "QUERY_FORGE_LLM_ANSWER_CLIENT, htp"
    })
    void answerReportsUnsupportedClient(String key, String client) throws Exception {
        var service = answerService(providerWithClient(key, client));

        assertThatThrownBy(() -> service.generateAnswer(RAW_QUERY, RAW_QUERY, "Spring", List.of()))
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessage(key + "=" + client + " is not a supported chat client; use http or spring_ai");
        assertThat(requests).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai", "gemini"})
    void rewriteReturnsHeuristicCandidateAfterTimeout(String provider) throws Exception {
        writeRewritePrompt();
        var environment = slowProvider(provider);
        var service = new RewriteCandidateService(mapper, environment, shortTimeoutGateway(environment, 45));

        var generation = service.buildObservedCandidates(RAW_QUERY, mapper.createObjectNode(), List.of(), 1,
                "detailed_intent", false, mapper.createObjectNode());

        assertThat(generation.candidates()).containsExactly(new CandidateTemplate("explicit_standalone", RAW_QUERY));
        assertDiagnostics(generation.diagnostics(), new GenerationDiagnostics(true, false, true, 1, REWRITE_PROMPT,
                provider, "rewrite-model", ChatTransport.HTTP, "provider_response_unusable", "IO", null, 0));
        assertThat(requests).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai", "gemini"})
    void plannerReturnsOriginalQueryAfterTimeout(String provider) throws Exception {
        var environment = slowProvider(provider);
        var service = new AgenticQueryPlannerService(mapper, environment, shortTimeoutGateway(environment, 45), new SimpleMeterRegistry());

        var plan = service.plan(RAW_QUERY, plannerConfig(), mapper.createObjectNode(), List.of(), 2);

        assertThat(plan.fallbackApplied()).isTrue();
        assertThat(plan.subqueries()).extracting("query").containsExactly(RAW_QUERY);
        assertThat(requests).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai", "gemini"})
    void answerReportsTimeoutWithoutRetry(String provider) throws Exception {
        var environment = slowProvider(provider);
        var service = new ChatAnswerService(mapper, environment, shortTimeoutGateway(environment, 60));

        assertThatThrownBy(() -> service.generateAnswer(RAW_QUERY, RAW_QUERY, "Spring", List.of()))
                .isExactlyInstanceOf(AnswerGenerationException.class)
                .hasMessage("chat answer generation failed")
                .hasCauseInstanceOf(HttpTimeoutException.class);
        assertThat(requests).hasSize(1);
    }

    private RuntimeEnvService slowProvider(String provider) throws IOException {
        responseGate = new CountDownLatch(1);
        return provider(provider, 200, "{}");
    }

    private ChatModelGateway shortTimeoutGateway(RuntimeEnvService environment, int expectedSeconds) {
        return new ChatModelGateway(environment, new HttpChatClient(mapper), new SpringAiChatClient(),
                mock(LlmUsageService.class), new SimpleMeterRegistry()) {
            @Override
            public ChatCompletionResult complete(ChatCompletionRequest request) {
                assertThat(request.timeout()).isEqualTo(Duration.ofSeconds(expectedSeconds));
                return super.complete(new ChatCompletionRequest(request.stage(), request.provider(), request.model(),
                        request.baseUrl(), request.apiKey(), request.systemPrompt(), request.userPrompt(),
                        request.temperature(), request.maxOutputTokens(), Duration.ofSeconds(1)));
            }
        };
    }

    private RuntimeEnvService providerWithClient(String key, String client) throws IOException {
        var environment = provider(200, "{}");
        when(environment.getOrDefault(key, "")).thenReturn(client);
        return environment;
    }

    private RewriteCandidateService rewriteService(RuntimeEnvService environment) {
        return new RewriteCandidateService(mapper, environment, gateway(environment));
    }

    private AgenticQueryPlannerService plannerService(RuntimeEnvService environment) {
        return new AgenticQueryPlannerService(mapper, environment, gateway(environment), new SimpleMeterRegistry());
    }

    private ChatAnswerService answerService(RuntimeEnvService environment) {
        return new ChatAnswerService(mapper, environment, gateway(environment));
    }

    private ChatModelGateway gateway(RuntimeEnvService environment) {
        return new ChatModelGateway(environment, new HttpChatClient(mapper), new SpringAiChatClient(),
                mock(LlmUsageService.class), new SimpleMeterRegistry());
    }

    private static Stream<Arguments> providerFailures() {
        return Stream.of("openai", "gemini")
                .flatMap(provider -> Stream.of(Failure.values()).map(failure -> Arguments.of(provider, failure)));
    }

    private static Stream<Arguments> plannerFailures() {
        return providerFailures().filter(arguments ->
                !List.of("openai", Failure.UNAVAILABLE).equals(List.of(arguments.get())));
    }

    private RuntimeEnvService failingProvider(String provider, Failure failure) throws IOException {
        boolean openAi = "openai".equals(provider);
        int status = failure.statusCode() == null ? 200 : failure.statusCode();
        String body = switch (failure) {
            case EMPTY_CONTENT -> openAi ? openAiBody("") : geminiBody("");
            case NO_RESULT -> openAi ? "{\"choices\":[]}" : "{\"candidates\":[]}";
            case INVALID_JSON -> openAi ? openAiBody("not JSON") : geminiBody("not JSON");
            default -> "not JSON";
        };
        var environment = provider(provider, status, body);
        if (failure == Failure.MISSING_KEY) {
            when(environment.get("OPENAI_API_KEY")).thenReturn(null);
            when(environment.getOrDefault("OPENAI_API_KEY", "")).thenReturn("");
            when(environment.get("QUERY_FORGE_GEMINI_API_KEY")).thenReturn(null);
        }
        return environment;
    }

    private String writeRewritePrompt() throws IOException {
        String systemPrompt = "Rewrite this query and return JSON {\"candidates\": []}.\n";
        Path rewriteDirectory = Files.createDirectory(promptRoot.resolve("rewrite"));
        Files.writeString(rewriteDirectory.resolve(REWRITE_PROMPT), systemPrompt);
        return systemPrompt;
    }

    private ChatRuntimeConfigResponse plannerConfig() {
        var config = mock(ChatRuntimeConfigResponse.class);
        when(config.domainId()).thenReturn(UUID.fromString("11111111-1111-1111-1111-111111111111"));
        when(config.domainKey()).thenReturn("spring");
        when(config.displayName()).thenReturn("Spring");
        when(config.sourceLanguage()).thenReturn("en");
        return config;
    }

    private String openAiBody(String content) {
        var envelope = mapper.createObjectNode();
        envelope.putArray("choices").addObject().putObject("message").put("content", content);
        return envelope.toString();
    }

    private String geminiBody(String content) {
        var envelope = mapper.createObjectNode();
        envelope.putArray("candidates").addObject().putObject("content").putArray("parts").addObject()
                .put("text", content);
        return envelope.toString();
    }

    private RuntimeEnvService provider(int status, String content) throws IOException {
        return provider("openai", status, openAiBody(content));
    }

    private RuntimeEnvService provider(String provider, int status, String body) throws IOException {
        byte[] response = body.getBytes(StandardCharsets.UTF_8);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> capture(exchange, status, response));
        server.start();

        String root = "http://127.0.0.1:" + server.getAddress().getPort();
        var values = Map.of(
                "QUERY_FORGE_LLM_PROVIDER", provider,
                "QUERY_FORGE_LLM_MODEL", "answer-model",
                "QUERY_FORGE_LLM_REWRITE_MODEL", "rewrite-model",
                "QUERY_FORGE_LLM_PLANNER_MODEL", "planner-model",
                "QUERY_FORGE_LLM_MAX_OUTPUT_TOKENS", "263",
                "QUERY_FORGE_OPENAI_BASE_URL", root + "/v1/",
                "OPENAI_API_KEY", "fixture-key",
                "QUERY_FORGE_GEMINI_BASE_URL", root + "/",
                "QUERY_FORGE_GEMINI_API_KEY", "gemini+key",
                "PROMPT_ROOT", promptRoot.toString()
        );
        var environment = mock(RuntimeEnvService.class);
        when(environment.getOrDefault(anyString(), anyString())).thenAnswer(invocation ->
                values.getOrDefault(invocation.getArgument(0), invocation.getArgument(1)));
        when(environment.get(anyString())).thenAnswer(invocation -> values.get(invocation.getArgument(0)));
        when(environment.getOrDefault("QUERY_FORGE_LLM_CLIENT", "")).thenReturn("http");
        return environment;
    }

    private void capture(HttpExchange exchange, int status, byte[] response) throws IOException {
        try (exchange) {
            var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.add(new CapturedRequest(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                    exchange.getRequestURI().getRawQuery(), exchange.getRequestHeaders().getFirst("Authorization"), body));
            awaitResponseGate();
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, response.length);
            exchange.getResponseBody().write(response);
        }
    }

    private void awaitResponseGate() {
        try {
            responseGate.await();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private JsonNode openAiRequest(String model, double temperature) throws IOException {
        assertThat(requests).hasSize(1);
        CapturedRequest request = requests.getFirst();
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/v1/chat/completions");
        assertThat(request.authorization()).isEqualTo("Bearer fixture-key");
        JsonNode payload = mapper.readTree(request.body());
        assertThat(payload.path("model").asText()).isEqualTo(model);
        assertThat(payload.path("temperature").asDouble()).isEqualTo(temperature);
        assertThat(payload.path("max_tokens").asInt()).isEqualTo(263);
        assertThat(payload.at("/response_format/type").asText()).isEqualTo("json_object");
        assertThat(payload.path("messages").size()).isEqualTo(2);
        assertThat(payload.at("/messages/0/role").asText()).isEqualTo("system");
        assertThat(payload.at("/messages/1/role").asText()).isEqualTo("user");
        return payload;
    }

    private JsonNode userMessage(JsonNode payload) throws IOException {
        return mapper.readTree(payload.at("/messages/1/content").asText());
    }

    private JsonNode geminiRequest(String model, double temperature) throws IOException {
        assertThat(requests).hasSize(1);
        CapturedRequest request = requests.getFirst();
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/v1beta/models/" + model + ":generateContent");
        assertThat(request.query()).isEqualTo("key=gemini%2Bkey");
        assertThat(request.authorization()).isNull();
        JsonNode payload = mapper.readTree(request.body());
        assertThat(payload.fieldNames()).toIterable()
                .containsExactlyInAnyOrder("systemInstruction", "contents", "generationConfig");
        assertThat(payload.path("systemInstruction").has("role")).isFalse();
        assertThat(payload.at("/systemInstruction/parts").size()).isEqualTo(1);
        assertThat(payload.path("contents").size()).isEqualTo(1);
        assertThat(payload.at("/contents/0/role").asText()).isEqualTo("user");
        assertThat(payload.at("/contents/0/parts").size()).isEqualTo(1);
        assertThat(payload.path("generationConfig")).isEqualTo(mapper.createObjectNode()
                .put("responseMimeType", "application/json")
                .put("temperature", temperature)
                .put("maxOutputTokens", 263));
        return payload;
    }

    private JsonNode geminiUserMessage(JsonNode payload) throws IOException {
        return mapper.readTree(payload.at("/contents/0/parts/0/text").asText());
    }

    private void assertDiagnostics(GenerationDiagnostics actual, GenerationDiagnostics expected) {
        assertThat(actual).usingRecursiveComparison().ignoringFields("latencyMs").isEqualTo(expected);
    }

    private enum Failure {
        UNAUTHORIZED, PAYMENT_REQUIRED, RATE_LIMITED, UNAVAILABLE,
        EMPTY_CONTENT, NO_RESULT, INVALID_JSON, MALFORMED_BODY, MISSING_KEY;

        int expectedCalls() {
            return this == MISSING_KEY ? 0 : 1;
        }

        Integer statusCode() {
            return switch (this) {
                case UNAUTHORIZED -> 401;
                case PAYMENT_REQUIRED -> 402;
                case RATE_LIMITED -> 429;
                case UNAVAILABLE -> 503;
                default -> null;
            };
        }

        String type() {
            return switch (this) {
                case EMPTY_CONTENT, NO_RESULT -> name();
                case INVALID_JSON -> GenerationDiagnostics.UNPARSEABLE_CONTENT;
                case MALFORMED_BODY -> "IO";
                case MISSING_KEY -> "CONFIGURATION";
                default -> "HTTP_STATUS";
            };
        }
    }

    private record CapturedRequest(String method, String path, String query, String authorization, String body) {
    }
}
