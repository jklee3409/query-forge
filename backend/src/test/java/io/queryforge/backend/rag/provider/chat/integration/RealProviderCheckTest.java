package io.queryforge.backend.rag.provider.chat.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.queryforge.backend.admin.pipeline.configuration.AdminPipelineProperties;
import io.queryforge.backend.rag.chat.answer.service.ChatAnswerService;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionRequest;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult;
import io.queryforge.backend.rag.provider.chat.dto.ChatTransport;
import io.queryforge.backend.rag.provider.chat.gateway.ChatModelGateway;
import io.queryforge.backend.rag.provider.chat.gateway.HttpChatClient;
import io.queryforge.backend.rag.provider.chat.gateway.SpringAiChatClient;
import io.queryforge.backend.rag.provider.environment.model.ChatModelSettings.Stage;
import io.queryforge.backend.rag.provider.environment.service.RuntimeEnvService;
import io.queryforge.backend.rag.provider.usage.service.LlmUsageService;
import io.queryforge.backend.rag.retrieval.agentic.planning.service.AgenticQueryPlannerService;
import io.queryforge.backend.rag.retrieval.candidate.model.RetrievalDoc;
import io.queryforge.backend.rag.retrieval.memory.model.MemoryCandidate;
import io.queryforge.backend.rag.retrieval.rewrite.service.RewriteCandidateService;
import io.queryforge.backend.rag.runtime.configuration.dto.ChatConfigDtos.ChatRuntimeConfigResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Manual check that calls the real Gemini API with the configured key. The calls are billed, so run it only
 * after the cost is approved. Each test sends at most 4 generation requests, 12 for the whole class.
 */
@EnabledIfEnvironmentVariable(named = "QUERY_FORGE_REAL_PROVIDER_CHECK", matches = "true")
class RealProviderCheckTest {

    private static final int MAX_CALLS = 4;
    private static final String MODEL = "gemini-2.5-flash-lite";
    private static final String QUERY = "Spring Security에서 필터 실행 순서를 바꾸려면 어떻게 하나요?";

    private final ObjectMapper mapper = new ObjectMapper();
    private final List<ChatCompletionResult> results = new ArrayList<>();
    private String client;

    @Test
    void planner() {
        var config = mock(ChatRuntimeConfigResponse.class);
        when(config.domainId()).thenReturn(UUID.fromString("11111111-1111-1111-1111-111111111111"));
        when(config.domainKey()).thenReturn("spring");
        when(config.displayName()).thenReturn("Spring");
        when(config.sourceLanguage()).thenReturn("en");
        var environment = environment(Stage.PLANNER);
        var service = new AgenticQueryPlannerService(mapper, environment, gateway(environment), new SimpleMeterRegistry());

        compare(Stage.PLANNER, () -> {
            var plan = service.plan(QUERY, config, mapper.createObjectNode(), List.of(), 3);
            return new Summary(!plan.fallbackApplied(), "subqueries=" + plan.subqueries().size());
        });
    }

    @Test
    void answer() {
        var environment = environment(Stage.ANSWER);
        var service = new ChatAnswerService(mapper, environment, gateway(environment));
        var evidence = List.of(
                new RetrievalDoc("doc-1", "chunk-1", "Use HttpSecurity.addFilterBefore(filter, beforeFilter) or "
                        + "addFilterAfter(filter, afterFilter) to place a filter in the SecurityFilterChain.", 0.9d),
                new RetrievalDoc("doc-2", "chunk-2", "FilterChainProxy invokes the security filters in the order "
                        + "in which they are declared in the SecurityFilterChain.", 0.7d));

        compare(Stage.ANSWER, () -> {
            var answer = service.generateAnswer(QUERY, QUERY, "Spring", evidence);
            return new Summary(!answer.answerText().isBlank(), "citations=" + answer.citedChunkIds().size());
        });
    }

    @Test
    void rewrite() {
        var environment = environment(Stage.REWRITE);
        var service = new RewriteCandidateService(mapper, environment, gateway(environment));
        var memory = new MemoryCandidate(null, "SecurityFilterChain에 커스텀 필터를 특정 필터 앞에 추가하는 방법",
                "doc-1", null, mapper.createArrayNode().add("SecurityFilterChain"), mapper.createObjectNode(),
                0.8d, "A", null, null, null, null, null);

        compare(Stage.REWRITE, () -> {
            var generation = service.buildObservedCandidates(QUERY, mapper.createObjectNode(), List.of(memory), 2,
                    "compact_anchor", true, mapper.createObjectNode());
            assertThat(generation.diagnostics().transport()).isEqualTo(results.getLast().transport());
            return new Summary(generation.diagnostics().succeeded(), "candidates=" + generation.candidates().size());
        });
    }

    private void compare(Stage stage, Supplier<Summary> feature) {
        List<Boolean> succeeded = new ArrayList<>();
        for (int round = 1; round <= 2; round++) {
            for (ChatTransport transport : ChatTransport.values()) {
                client = transport == ChatTransport.HTTP ? "http" : "spring_ai";
                int before = results.size();
                long started = System.nanoTime();
                Summary summary;
                try {
                    summary = feature.get();
                } catch (RuntimeException exception) {
                    summary = new Summary(false, exception.getClass().getSimpleName());
                }
                long latencyMs = (System.nanoTime() - started) / 1_000_000L;
                var sent = results.subList(before, results.size());
                System.out.printf("REAL %s round=%d client=%s succeeded=%s latencyMs=%d calls=%d %s %s%n",
                        stage, round, client, summary.succeeded(), latencyMs,
                        sent.stream().mapToInt(ChatCompletionResult::httpCalls).sum(), summary.detail(),
                        sent.stream().map(this::describe).toList());
                succeeded.add(summary.succeeded() && sent.stream().allMatch(result -> result.transport() == transport));
            }
        }
        assertThat(succeeded).containsOnly(true);
        assertThat(results).extracting(ChatCompletionResult::responseModel).containsOnly(MODEL);
    }

    private String describe(ChatCompletionResult result) {
        return result.transport() + "/" + (result.succeeded() ? result.responseModel()
                : result.failure().type() + " " + result.failure().statusCode());
    }

    private ChatModelGateway gateway(RuntimeEnvService environment) {
        return new ChatModelGateway(environment, new HttpChatClient(mapper), new SpringAiChatClient(),
                mock(LlmUsageService.class), new SimpleMeterRegistry()) {
            @Override
            public ChatCompletionResult complete(ChatCompletionRequest request) {
                if (request.openAi() || !MODEL.equals(request.model()) || request.maxOutputTokens() > 384
                        || results.stream().mapToInt(ChatCompletionResult::httpCalls).sum() >= MAX_CALLS) {
                    throw new IllegalStateException("the request is outside the approved check");
                }
                ChatCompletionResult result = super.complete(request);
                results.add(result);
                return result;
            }
        };
    }

    private RuntimeEnvService environment(Stage stage) {
        var properties = new AdminPipelineProperties("..", null, null, null, null, null, null, null, null, null,
                null, null, null, 0, 0);
        return new RuntimeEnvService(properties) {
            @Override
            public String get(String key) {
                return ("QUERY_FORGE_LLM_" + stage + "_CLIENT").equals(key) ? client : super.get(key);
            }
        };
    }

    private record Summary(boolean succeeded, String detail) {
    }
}
