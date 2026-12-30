package io.queryforge.backend.rag.provider.chat.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.queryforge.backend.rag.chat.answer.service.ChatAnswerService;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionRequest;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult.FailureType;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult.Usage;
import io.queryforge.backend.rag.provider.chat.dto.ChatTransport;
import io.queryforge.backend.rag.provider.chat.gateway.ChatModelGateway;
import io.queryforge.backend.rag.provider.chat.gateway.HttpChatClient;
import io.queryforge.backend.rag.provider.chat.gateway.SpringAiChatClient;
import io.queryforge.backend.rag.provider.environment.model.RewriteModelSelection;
import io.queryforge.backend.rag.provider.environment.service.RuntimeEnvService;
import io.queryforge.backend.rag.provider.usage.service.LlmUsageService;
import io.queryforge.backend.rag.retrieval.agentic.planning.service.AgenticQueryPlannerService;
import io.queryforge.backend.rag.retrieval.candidate.model.RetrievalDoc;
import io.queryforge.backend.rag.retrieval.rewrite.dto.RewriteDtos.GenerationDiagnostics;
import io.queryforge.backend.rag.retrieval.rewrite.service.RewriteCandidateService;
import io.queryforge.backend.rag.runtime.configuration.dto.ChatConfigDtos.ChatRuntimeConfigResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Sends the same feature input over direct HTTP and Spring AI and compares the requests and the feature results.
 */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ChatTransportEquivalenceTest {

    private static final String HTTP = "http";
    private static final String SPRING_AI = "spring_ai";
    private static final String RAW_QUERY = "How does {Order} work?";
    private static final String TOP_P = "answer-model=0.95,rewrite-model=0.95,planner-model=0.95,gemini-eval=0.95";

    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, String> values = new HashMap<>();
    private final List<CapturedRequest> requests = new CopyOnWriteArrayList<>();
    private final List<ChatCompletionResult> results = new ArrayList<>();
    private final CountDownLatch slowResponse = new CountDownLatch(1);

    @TempDir
    Path promptRoot;
    private HttpServer server;
    private Reply reply;
    private Duration shortTimeout;

    @BeforeEach
    void startProvider() throws IOException {
        Path rewriteDirectory = Files.createDirectory(promptRoot.resolve("rewrite"));
        Files.writeString(rewriteDirectory.resolve("selective_rewrite_detailed_intent_v1.md"),
                "Rewrite this query and return JSON {\"candidates\": []}.\n");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::respond);
        server.start();
        String root = "http://127.0.0.1:" + server.getAddress().getPort();
        values.putAll(Map.of(
                "QUERY_FORGE_LLM_MODEL", "answer-model",
                "QUERY_FORGE_LLM_REWRITE_MODEL", "rewrite-model",
                "QUERY_FORGE_LLM_PLANNER_MODEL", "planner-model",
                "QUERY_FORGE_LLM_MAX_OUTPUT_TOKENS", "263",
                "QUERY_FORGE_LLM_GEMINI_VERIFIED_TOP_P", TOP_P,
                "QUERY_FORGE_OPENAI_BASE_URL", root + "/v1/",
                "OPENAI_API_KEY", "fixture-key",
                "QUERY_FORGE_GEMINI_BASE_URL", root + "/",
                "QUERY_FORGE_GEMINI_API_KEY", "gemini+key",
                "PROMPT_ROOT", promptRoot.toString()
        ));
    }

    @AfterEach
    void stopProvider() {
        slowResponse.countDown();
        server.stop(0);
    }

    @ParameterizedTest
    @MethodSource("combinations")
    void requestAndResultAreTheSame(Feature feature, String provider) throws Exception {
        reply = success(provider, feature.content);

        Outcome http = run(feature, provider, HTTP);
        Outcome springAi = run(feature, provider, SPRING_AI);

        assertThat(springAi.result()).isEqualTo(http.result());
        assertThat(http.completions()).singleElement().satisfies(completion -> assertCompleted(completion, ChatTransport.HTTP));
        assertThat(springAi.completions()).singleElement()
                .satisfies(completion -> assertCompleted(completion, ChatTransport.SPRING_AI));
        assertSameRequest(provider, http, springAi);
    }

    @ParameterizedTest
    @CsvSource({"PLANNER, openai", "PLANNER, gemini", "ANSWER, openai", "ANSWER, gemini",
            "REWRITE, openai", "REWRITE, gemini"})
    void featureUsesSpringAiByDefault(Feature feature, String provider) throws Exception {
        reply = success(provider, feature.content);

        Outcome http = run(feature, provider, HTTP);
        Outcome byDefault = run(feature, provider, null);

        assertThat(byDefault.result()).isEqualTo(http.result());
        assertThat(byDefault.completions()).singleElement()
                .satisfies(completion -> assertCompleted(completion, ChatTransport.SPRING_AI));
        assertSameRequest(provider, http, byDefault);
    }

    @Test
    void everyRewriteEntryPointUsesSpringAiByDefault() {
        reply = success("openai", Feature.REWRITE.content);
        var selection = new RewriteModelSelection("openai", "selected-model");
        List<FeatureCall> entryPoints = List.of(
                gateway -> rewrite(gateway, null),
                gateway -> rewrite(gateway, selection),
                gateway -> new RewriteCandidateService(mapper, environment(), gateway).buildCandidates(RAW_QUERY,
                        mapper.createObjectNode(), List.of(), 1, "detailed_intent", true, mapper.createObjectNode()),
                gateway -> new RewriteCandidateService(mapper, environment(), gateway).buildCandidates(RAW_QUERY,
                        mapper.createObjectNode(), List.of(), 1, "detailed_intent", true, mapper.createObjectNode(),
                        selection));

        for (FeatureCall entryPoint : entryPoints) {
            assertThat(capture("openai", null, entryPoint).completions()).singleElement()
                    .satisfies(completion -> assertCompleted(completion, ChatTransport.SPRING_AI));
        }
    }

    @ParameterizedTest
    @CsvSource({"openai, 0", "openai, -1", "gemini, 0", "gemini, -1"})
    void plannerForwardsNonPositiveOutputLimit(String provider, String limit) throws Exception {
        values.put("QUERY_FORGE_LLM_MAX_OUTPUT_TOKENS", limit);
        reply = success(provider, Feature.PLANNER.content);

        Outcome http = run(Feature.PLANNER, provider, HTTP);
        Outcome springAi = run(Feature.PLANNER, provider, SPRING_AI);

        assertThat(springAi.result()).isEqualTo(http.result());
        assertSameRequest(provider, http, springAi);
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai", "gemini"})
    void plannerSendsTheSameSchemaToAListedModel(String provider) throws Exception {
        values.put("QUERY_FORGE_LLM_STRUCTURED_OUTPUT_MODELS", "other-model, planner-model");
        reply = success(provider, Feature.PLANNER.content);

        Outcome http = run(Feature.PLANNER, provider, HTTP);
        Outcome springAi = run(Feature.PLANNER, provider, SPRING_AI);

        assertThat(springAi.result()).isEqualTo(http.result());
        assertSameRequest(provider, http, springAi);
        JsonNode body = mapper.readTree(http.requests().getFirst().body());
        JsonNode schema = "openai".equals(provider)
                ? body.at("/response_format/json_schema/schema") : body.at("/generationConfig/responseJsonSchema");
        assertThat(schema.at("/properties/subqueries/items/required").toString()).isEqualTo("[\"query\",\"intent\"]");
    }

    @ParameterizedTest
    @CsvSource({"gemini, openai, gpt-eval", "openai, gemini, gemini-eval"})
    void explicitRewriteModelOverridesServerProvider(String serverProvider, String provider, String model) throws Exception {
        reply = success(provider, Feature.REWRITE.content);
        var selection = new RewriteModelSelection(provider, model);

        Outcome http = capture(serverProvider, HTTP, gateway -> rewrite(gateway, selection));
        Outcome springAi = capture(serverProvider, SPRING_AI, gateway -> rewrite(gateway, selection));

        assertThat(springAi.result()).isEqualTo(http.result());
        assertThat(springAi.result().toString()).contains("provider=" + provider, "model=" + model);
        assertThat(springAi.completions()).extracting(ChatCompletionResult::transport)
                .containsExactly(ChatTransport.SPRING_AI);
        assertSameRequest(provider, http, springAi);
    }

    @ParameterizedTest
    @MethodSource("failures")
    void failureIsHandledTheSame(Feature feature, String provider, FailureCase failure) throws Exception {
        reply = failure.reply(this, provider);
        if (failure == FailureCase.MISSING_KEY) {
            values.keySet().removeAll(List.of("OPENAI_API_KEY", "QUERY_FORGE_GEMINI_API_KEY"));
        }
        if (failure == FailureCase.TIMEOUT) {
            shortTimeout = Duration.ofSeconds(1);
        }

        Outcome http = run(feature, provider, HTTP);
        Outcome springAi = run(feature, provider, SPRING_AI);

        assertThat(springAi.result()).isEqualTo(http.result());
        int calls = failure == FailureCase.MISSING_KEY ? 0
                : failure == FailureCase.UNAVAILABLE && feature == Feature.ANSWER && "gemini".equals(provider) ? 2 : 1;
        assertThat(http.requests()).hasSize(calls);
        assertThat(springAi.requests()).hasSize(calls);
        assertThat(springAi.completions()).extracting(ChatCompletionResult::transport)
                .containsOnly(ChatTransport.SPRING_AI);
        assertThat(springAi.completions().stream().mapToInt(ChatCompletionResult::httpCalls).sum()).isEqualTo(calls);
        assertThat(springAi.completions()).extracting(this::failureSummary)
                .isEqualTo(http.completions().stream().map(this::failureSummary).toList());
        assertThat(springAi.completions()).allSatisfy(completion -> {
            if (!completion.succeeded() && List.of(FailureType.HTTP_STATUS, FailureType.IO).contains(completion.failure().type())) {
                assertThat(completion.failure().cause()).isNotNull();
            }
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"REWRITE", "PLANNER", "ANSWER"})
    void geminiWithoutVerifiedTopPSendsTheDirectRequest(Feature feature) throws Exception {
        values.remove("QUERY_FORGE_LLM_GEMINI_VERIFIED_TOP_P");
        reply = success("gemini", feature.content);

        Outcome http = run(feature, "gemini", HTTP);
        Outcome springAi = run(feature, "gemini", SPRING_AI);

        assertThat(springAi.result()).isEqualTo(http.result());
        assertThat(springAi.completions()).extracting(ChatCompletionResult::transport)
                .containsExactly(ChatTransport.HTTP);
        assertThat(springAi.requests()).isEqualTo(http.requests());
    }

    @ParameterizedTest
    @CsvSource({"openai, http, 100, 20", "openai, spring_ai, 100, 20", "gemini, http, 100, 45", "gemini, spring_ai, 100, 45"})
    void readsTheReportedTokens(String provider, String client, long input, long output) throws Exception {
        reply = withUsage(provider, success(provider, Feature.REWRITE.content));
        assertThat(run(Feature.REWRITE, provider, client).completions()).singleElement()
                .extracting(ChatCompletionResult::usage).isEqualTo(new Usage(input, output));

        // The provider bills a response without text as well.
        reply = withUsage(provider, success(provider, ""));
        assertThat(run(Feature.REWRITE, provider, client).completions()).singleElement().satisfies(completion -> {
            assertThat(completion.succeeded()).isFalse();
            assertThat(completion.usage()).isEqualTo(new Usage(input, output));
        });
    }

    private Reply withUsage(String provider, Reply reply) throws IOException {
        ObjectNode envelope = (ObjectNode) mapper.readTree(reply.body());
        if ("openai".equals(provider)) {
            envelope.putObject("usage").put("prompt_tokens", 100).put("completion_tokens", 20).put("total_tokens", 120);
        } else {
            envelope.putObject("usageMetadata").put("promptTokenCount", 100).put("candidatesTokenCount", 20)
                    .put("thoughtsTokenCount", 25).put("totalTokenCount", 145);
        }
        return new Reply(reply.status(), envelope.toString());
    }

    private static Stream<Arguments> combinations() {
        return Stream.of(Feature.values())
                .flatMap(feature -> Stream.of("openai", "gemini").map(provider -> Arguments.of(feature, provider)));
    }

    private static Stream<Arguments> failures() {
        return combinations().flatMap(combination -> Stream.of(FailureCase.values())
                .filter(failure -> !failure.geminiOnly || "gemini".equals(combination.get()[1]))
                .map(failure -> Arguments.of(combination.get()[0], combination.get()[1], failure)));
    }

    private void assertCompleted(ChatCompletionResult completion, ChatTransport transport) {
        assertThat(completion.succeeded()).isTrue();
        assertThat(completion.transport()).isEqualTo(transport);
        assertThat(completion.httpCalls()).isEqualTo(1);
        assertThat(completion.responseModel()).isEqualTo("response-model");
    }

    private String failureSummary(ChatCompletionResult completion) {
        return completion.succeeded() ? "succeeded: " + completion.text()
                : completion.failure().type() + " " + completion.failure().statusCode();
    }

    private void assertSameRequest(String provider, Outcome http, Outcome springAi) throws IOException {
        CapturedRequest direct = http.requests().getFirst();
        CapturedRequest adapted = springAi.requests().getFirst();
        assertThat(http.requests()).hasSize(1);
        assertThat(springAi.requests()).hasSize(1);
        assertThat(direct.userAgent()).startsWith("Java-http-client");
        assertThat(adapted.userAgent()).doesNotStartWith("Java-http-client");
        assertThat(adapted.method()).isEqualTo(direct.method());
        assertThat(adapted.path()).isEqualTo(direct.path());

        ObjectNode body = (ObjectNode) mapper.readTree(adapted.body());
        if ("openai".equals(provider)) {
            assertThat(adapted.authorization()).isEqualTo(direct.authorization()).isEqualTo("Bearer fixture-key");
            assertThat(adapted.query()).isNull();
        } else {
            assertThat(direct.query()).isEqualTo("key=gemini%2Bkey");
            assertThat(adapted.query()).isNull();
            assertThat(adapted.geminiKey()).isEqualTo("gemini+key");
            assertThat(((ObjectNode) body.path("systemInstruction")).remove("role").asText()).isEqualTo("user");
            assertThat(((ObjectNode) body.path("generationConfig")).remove("topP").asDouble()).isEqualTo(0.95d);
        }
        assertThat(body).isEqualTo(mapper.readTree(direct.body()));
    }

    private Outcome run(Feature feature, String provider, String client) throws Exception {
        return capture(provider, client, gateway -> switch (feature) {
            case REWRITE -> rewrite(gateway, null);
            case PLANNER -> new AgenticQueryPlannerService(mapper, environment(), gateway, new SimpleMeterRegistry())
                    .plan(RAW_QUERY, plannerConfig(), mapper.createObjectNode(), List.of(), 2);
            case ANSWER -> new ChatAnswerService(mapper, environment(), gateway).generateAnswer(
                    RAW_QUERY, "Order filter chain", "Spring",
                    List.of(new RetrievalDoc("doc-1", "chunk-1", "First {Order}", 0.8)));
        });
    }

    private Object rewrite(ChatModelGateway gateway, RewriteModelSelection selection) {
        var generation = new RewriteCandidateService(mapper, environment(), gateway).buildObservedCandidates(
                RAW_QUERY, mapper.createObjectNode(), List.of(), 1, "detailed_intent", true,
                mapper.createObjectNode(), selection);
        GenerationDiagnostics diagnostics = generation.diagnostics();
        assertThat(diagnostics.transport()).isEqualTo(diagnostics.attempted() ? results.getLast().transport() : null);
        return List.of(generation.candidates(), new GenerationDiagnostics(
                diagnostics.attempted(), diagnostics.succeeded(), diagnostics.heuristicFallback(),
                diagnostics.attemptCount(), diagnostics.promptAssetId(), diagnostics.provider(), diagnostics.model(),
                null, diagnostics.failureReason(), diagnostics.failureType(),
                diagnostics.failureStatusCode(), 0));
    }

    private Outcome capture(String provider, String client, FeatureCall call) {
        values.put("QUERY_FORGE_LLM_PROVIDER", provider);
        if (client == null) {
            values.remove("QUERY_FORGE_LLM_CLIENT");
        } else {
            values.put("QUERY_FORGE_LLM_CLIENT", client);
        }
        requests.clear();
        results.clear();
        Object result;
        try {
            result = call.run(recordingGateway());
        } catch (IllegalStateException exception) {
            result = exception.getClass().getSimpleName() + ": " + exception.getMessage();
        }
        return new Outcome(result, List.copyOf(requests), List.copyOf(results));
    }

    private ChatModelGateway recordingGateway() {
        return new ChatModelGateway(environment(), new HttpChatClient(mapper), new SpringAiChatClient(),
                mock(LlmUsageService.class), new SimpleMeterRegistry()) {
            @Override
            public ChatCompletionResult complete(ChatCompletionRequest request) {
                ChatCompletionResult result = super.complete(shortTimeout == null ? request : new ChatCompletionRequest(
                        request.stage(), request.provider(), request.model(), request.baseUrl(), request.apiKey(),
                        request.systemPrompt(), request.userPrompt(), request.temperature(),
                        request.maxOutputTokens(), shortTimeout));
                results.add(result);
                return result;
            }
        };
    }

    private RuntimeEnvService environment() {
        var environment = mock(RuntimeEnvService.class);
        when(environment.getOrDefault(anyString(), anyString())).thenAnswer(call ->
                values.getOrDefault(call.getArgument(0), call.getArgument(1)));
        when(environment.get(anyString())).thenAnswer(call -> values.get(call.getArgument(0)));
        return environment;
    }

    private ChatRuntimeConfigResponse plannerConfig() {
        var config = mock(ChatRuntimeConfigResponse.class);
        when(config.domainId()).thenReturn(UUID.fromString("11111111-1111-1111-1111-111111111111"));
        when(config.domainKey()).thenReturn("spring");
        when(config.displayName()).thenReturn("Spring");
        when(config.sourceLanguage()).thenReturn("en");
        return config;
    }

    private Reply success(String provider, String... parts) {
        return new Reply(200, "openai".equals(provider) ? openAiBody(parts[0]) : geminiBody(parts));
    }

    private String openAiBody(String content) {
        ObjectNode envelope = openAiEnvelope();
        envelope.withArray("choices").addObject().put("index", 0).put("finish_reason", "stop")
                .putObject("message").put("role", "assistant").put("content", content);
        return envelope.toString();
    }

    private ObjectNode openAiEnvelope() {
        ObjectNode envelope = mapper.createObjectNode().put("id", "completion-1").put("object", "chat.completion")
                .put("created", 1).put("model", "response-model");
        envelope.putArray("choices");
        return envelope;
    }

    private String geminiBody(String... parts) {
        ObjectNode envelope = mapper.createObjectNode().put("modelVersion", "response-model");
        ObjectNode candidate = envelope.putArray("candidates").addObject().put("finishReason", "STOP");
        var content = candidate.putObject("content").put("role", "model").putArray("parts");
        for (String part : parts) {
            content.addObject().put("text", part);
        }
        return envelope.toString();
    }

    private void respond(HttpExchange exchange) throws IOException {
        try (exchange) {
            var headers = exchange.getRequestHeaders();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.add(new CapturedRequest(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                    exchange.getRequestURI().getRawQuery(), headers.getFirst("Authorization"),
                    headers.getFirst("x-goog-api-key"), headers.getFirst("User-Agent"), body));
            if (reply.body() == null) {
                slowResponse.await();
                return;
            }
            byte[] response = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            if (reply.status() == 503) {
                // OkHttp and some SDKs resend at once when they see this header.
                exchange.getResponseHeaders().set("Retry-After", "0");
            }
            exchange.sendResponseHeaders(reply.status(), response.length);
            exchange.getResponseBody().write(response);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private enum Feature {
        REWRITE("{\"candidates\":[{\"query\":\"Order filter chain\",\"label\":\"expanded\"}]}"),
        PLANNER("{\"subqueries\":[{\"query\":\"Order filter chain\",\"intent\":\"ordering\",\"weight\":0.8}]}"),
        ANSWER("{\"answer\":\"Ordered filters\",\"used_chunk_ids\":[\"chunk-1\",\"unknown\"]}");

        private final String content;

        Feature(String content) {
            this.content = content;
        }
    }

    private enum FailureCase {
        UNAUTHORIZED, RATE_LIMITED, UNAVAILABLE, EMPTY_CONTENT, NO_RESULT, INVALID_JSON, MALFORMED_BODY, MISSING_KEY,
        TIMEOUT, SPLIT_PARTS(true), NO_PARTS(true);

        private final boolean geminiOnly;

        FailureCase() {
            this(false);
        }

        FailureCase(boolean geminiOnly) {
            this.geminiOnly = geminiOnly;
        }

        private Reply reply(ChatTransportEquivalenceTest test, String provider) {
            String error = "{\"error\":{\"code\":500,\"message\":\"rejected\",\"status\":\"FAILED\"}}";
            return switch (this) {
                case UNAUTHORIZED -> new Reply(401, error);
                case RATE_LIMITED -> new Reply(429, error);
                case UNAVAILABLE -> new Reply(503, error);
                case EMPTY_CONTENT, MISSING_KEY -> test.success(provider, "");
                case NO_RESULT -> new Reply(200, "openai".equals(provider)
                        ? test.openAiEnvelope().toString() : "{\"candidates\":[],\"modelVersion\":\"response-model\"}");
                case INVALID_JSON -> test.success(provider, "not JSON");
                case MALFORMED_BODY -> new Reply(200, "not JSON");
                case TIMEOUT -> new Reply(200, null);
                case SPLIT_PARTS -> test.success(provider, "{\"answer\":", " ", "\"Ordered filters\"}");
                case NO_PARTS -> new Reply(200,
                        "{\"candidates\":[{\"finishReason\":\"SAFETY\"}],\"modelVersion\":\"response-model\"}");
            };
        }
    }

    @FunctionalInterface
    private interface FeatureCall {
        Object run(ChatModelGateway gateway);
    }

    private record Reply(int status, String body) {
    }

    private record Outcome(Object result, List<CapturedRequest> requests, List<ChatCompletionResult> completions) {
    }

    private record CapturedRequest(String method, String path, String query, String authorization, String geminiKey,
                                   String userAgent, String body) {
    }
}
