package io.queryforge.backend.rag.retrieval.agentic.planning.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionRequest;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult.Failure;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult.FailureType;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult;
import io.queryforge.backend.rag.provider.chat.dto.ChatTransport;
import io.queryforge.backend.rag.provider.chat.gateway.ChatModelGateway;
import io.queryforge.backend.rag.provider.chat.gateway.HttpChatClient;
import io.queryforge.backend.rag.provider.chat.gateway.SpringAiChatClient;
import io.queryforge.backend.rag.provider.environment.service.RuntimeEnvService;
import io.queryforge.backend.rag.provider.usage.service.LlmUsageService;
import io.queryforge.backend.rag.retrieval.agentic.planning.dto.AgenticPlanningDtos;
import io.queryforge.backend.rag.retrieval.agentic.planning.prompt.PlannerPrompt;
import io.queryforge.backend.rag.retrieval.agentic.planning.prompt.PlannerResponse;
import io.queryforge.backend.rag.retrieval.agentic.planning.prompt.PlannerResponseParser;
import io.queryforge.backend.rag.runtime.configuration.dto.ChatConfigDtos;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AgenticQueryPlannerServiceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Mock
    private RuntimeEnvService runtimeEnvService;
    @Mock
    private ChatModelGateway chatModelGateway;

    private AgenticQueryPlannerService plannerService;

    private final MeterRegistry meterRegistry = new SimpleMeterRegistry();

    @BeforeEach
    void setUp() {
        plannerService = new AgenticQueryPlannerService(objectMapper, runtimeEnvService,
                new ChatModelGateway(runtimeEnvService, new HttpChatClient(objectMapper), new SpringAiChatClient(),
                        mock(LlmUsageService.class), new SimpleMeterRegistry()), new SimpleMeterRegistry());
        lenient().when(runtimeEnvService.getOrDefault(anyString(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        lenient().when(runtimeEnvService.get(anyString())).thenReturn(null);
    }

    @Test
    void planFallsBackToOriginalQueryWhenLlmPlannerIsUnavailable() {
        UUID domainId = UUID.randomUUID();
        AgenticPlanningDtos.AgenticQueryPlan plan = plannerService.plan(
                "스프링 DB 연결 오류 설정 확인",
                config(domainId),
                objectMapper.createObjectNode(),
                List.of(),
                3
        );

        assertThat(plan.fallbackApplied()).isTrue();
        assertThat(plan.subqueries()).hasSize(1);
        assertThat(plan.subqueries().getFirst().query()).isEqualTo("스프링 DB 연결 오류 설정 확인");
        assertThat(plan.domainId()).isEqualTo(domainId);
    }

    @Test
    void planRemovesDuplicatesAndNeitherAsksForNorUsesModelWeights() {
        UUID domainId = UUID.randomUUID();
        AgenticQueryPlannerService gatewayPlanner = new AgenticQueryPlannerService(
                objectMapper,
                runtimeEnvService,
                chatModelGateway,
                new SimpleMeterRegistry()
        );
        when(runtimeEnvService.getOrDefault("QUERY_FORGE_LLM_PROVIDER", "gemini")).thenReturn("openai");
        when(runtimeEnvService.getOrDefault("QUERY_FORGE_LLM_MODEL", "gpt-4o-mini")).thenReturn("gpt-test");
        when(chatModelGateway.complete(any(ChatCompletionRequest.class)))
                .thenReturn(new ChatCompletionResult("""
                        {
                          "subqueries": [
                            {"query": "FilterChainProxy ordering", "intent": "filter_chain", "weight": 0.8},
                            {"query": "FilterChainProxy ordering", "intent": "duplicate", "weight": 0.2},
                            {"query": "SecurityFilterChain matching", "intent": "matching", "weight": 1.2}
                          ]
                        }
                        """, "gpt-test", ChatTransport.HTTP, 1, null));

        AgenticPlanningDtos.AgenticQueryPlan plan = gatewayPlanner.plan(
                "How does Spring Security filter ordering work?",
                config(domainId),
                objectMapper.createObjectNode(),
                List.of(),
                4
        );

        assertThat(plan.fallbackApplied()).isFalse();
        assertThat(plan.plannerModel()).isEqualTo("gpt-test");
        assertThat(plan.metadata().path("planner_provider").asText()).isEqualTo("openai");
        assertThat(plan.subqueries()).extracting(AgenticPlanningDtos.AgenticSubquery::query)
                .containsExactly("FilterChainProxy ordering", "SecurityFilterChain matching");
        assertThat(plan.subqueries()).extracting(AgenticPlanningDtos.AgenticSubquery::weight).containsExactly(1.0d, 1.0d);
        ArgumentCaptor<ChatCompletionRequest> request = ArgumentCaptor.forClass(ChatCompletionRequest.class);
        verify(chatModelGateway).complete(request.capture());
        assertThat(request.getValue().systemPrompt()).contains("\"intent\"").doesNotContain("weight");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("usableReplies")
    void readsThePlan(String name, String reply, List<String> expected) {
        AgenticPlanningDtos.AgenticQueryPlan plan = planFrom(new ChatCompletionResult(
                reply, "gemini-test", ChatTransport.SPRING_AI, 1, null));

        assertThat(plan.fallbackApplied()).isFalse();
        assertThat(plan.fallbackReason()).isNull();
        assertThat(plan.metadata().path("planner_prompt_hash").asText()).hasSize(32);
        assertThat(meterRegistry.get("queryforge.planner.plan").tag("result", "PLANNED").counter().count()).isEqualTo(1);
        assertThat(plan.subqueries()).extracting(row -> row.index() + " " + row.query() + " / " + row.intent())
                .isEqualTo(expected);
    }

    private static Stream<Arguments> usableReplies() {
        String plan = "{\"subqueries\": [{\"query\": \"filter order\", \"intent\": \"order\"}]}";
        List<String> planned = List.of("1 filter order / order");
        return Stream.of(
                Arguments.of("plain JSON", plan, planned),
                Arguments.of("code block", "```json\n" + plan + "\n```", planned),
                Arguments.of("text around the JSON", "Here is the plan:\n" + plan + "\nLet me know.", planned),
                Arguments.of("unknown fields",
                        "{\"note\": 1, \"subqueries\": [{\"query\": \"filter order\", \"intent\": \"order\", \"weight\": 0.8}]}",
                        planned),
                Arguments.of("missing intent", "{\"subqueries\": [{\"query\": \"filter order\"}]}",
                        List.of("1 filter order / subquery_1")),
                Arguments.of("items without a query",
                        "{\"subqueries\": [{\"intent\": \"a\"}, {\"query\": \"  \"}, null, {\"query\": \" filter  order \", \"intent\": \"order\"}]}",
                        planned),
                Arguments.of("duplicates and more than the maximum",
                        "{\"subqueries\": [{\"query\": \"a\"}, {\"query\": \"A\"}, {\"query\": \"b\"}, {\"query\": \"c\"}, {\"query\": \"d\"}]}",
                        List.of("1 a / subquery_1", "2 b / subquery_2", "3 c / subquery_3"))
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unusableReplies")
    @ExtendWith(OutputCaptureExtension.class)
    void searchesTheOriginalQueryWithoutAUsablePlan(
            String name, String failureType, ChatCompletionResult reply, CapturedOutput output
    ) {
        AgenticPlanningDtos.AgenticQueryPlan plan = planFrom(reply);

        assertThat(plan.fallbackApplied()).isTrue();
        assertThat(plan.plannerModel()).isEqualTo("fallback-original-query");
        assertThat(plan.subqueries()).extracting(AgenticPlanningDtos.AgenticSubquery::query).containsExactly("필터 순서는?");
        assertThat(plan.metadata().path("failure_type").asText()).isEqualTo(failureType);
        assertThat(meterRegistry.get("queryforge.planner.plan").tag("result", failureType).counter().count()).isEqualTo(1);
        if (reply.succeeded()) {
            assertThat(output).contains("type=" + failureType, "replyLength=" + reply.text().length())
                    .doesNotContain("필터 순서는?", "filter");
        }
    }

    private static Stream<Arguments> unusableReplies() {
        return Stream.of(
                Arguments.of("broken JSON", "INVALID_FORMAT", reply("{\"subqueries\": [{\"query\": \"filter")),
                Arguments.of("no JSON", "INVALID_FORMAT", reply("I cannot split this query.")),
                Arguments.of("blank text", "INVALID_FORMAT", reply(" ")),
                Arguments.of("missing field", "INVALID_FORMAT", reply("{\"plan\": []}")),
                Arguments.of("wrong type", "INVALID_FORMAT", reply("{\"subqueries\": \"filter order\"}")),
                Arguments.of("text items", "INVALID_FORMAT", reply("{\"subqueries\": [\"filter order\"]}")),
                Arguments.of("another field name", "INVALID_FORMAT", reply("{\"queries\": [{\"query\": \"filter order\"}]}")),
                Arguments.of("empty list", "NO_USABLE_SUBQUERY", reply("{\"subqueries\": []}")),
                Arguments.of("only blank queries", "NO_USABLE_SUBQUERY", reply("{\"subqueries\": [{\"query\": \"\"}, {\"intent\": \"order\"}]}")),
                Arguments.of("provider error", "HTTP_STATUS", new ChatCompletionResult(null, null, ChatTransport.SPRING_AI, 1,
                        new Failure(FailureType.HTTP_STATUS, 503, null))),
                Arguments.of("empty response", "EMPTY_CONTENT", new ChatCompletionResult(null, null, ChatTransport.SPRING_AI, 1,
                        new Failure(FailureType.EMPTY_CONTENT, null, null)))
        );
    }

    @Test
    void thePromptShowsTheShapeThatIsRead() {
        assertThat(new PlannerResponseParser(objectMapper).parse(PlannerPrompt.SYSTEM_PROMPT)).contains(
                new PlannerResponse(List.of(new PlannerResponse.Subquery("retrieval query", "short intent label"))));
    }

    private static ChatCompletionResult reply(String text) {
        return new ChatCompletionResult(text, "gemini-test", ChatTransport.SPRING_AI, 1, null);
    }

    private AgenticPlanningDtos.AgenticQueryPlan planFrom(ChatCompletionResult reply) {
        when(chatModelGateway.complete(any(ChatCompletionRequest.class))).thenReturn(reply);
        var plan = new AgenticQueryPlannerService(objectMapper, runtimeEnvService, chatModelGateway, meterRegistry)
                .plan("필터 순서는?", config(UUID.randomUUID()), objectMapper.createObjectNode(), List.of(), 3);
        // A reply that cannot be used is not requested again.
        verify(chatModelGateway, times(1)).complete(any(ChatCompletionRequest.class));
        return plan;
    }

    private ChatConfigDtos.ChatRuntimeConfigResponse config(UUID domainId) {
        return new ChatConfigDtos.ChatRuntimeConfigResponse(
                domainId,
                "spring",
                "Spring",
                "en",
                true,
                "selective_rewrite",
                List.of("C"),
                "full_gating",
                null,
                null,
                List.of(),
                List.of(),
                "compact_anchor",
                true,
                false,
                "local",
                "intfloat/multilingual-e5-small",
                "hybrid",
                20,
                0.6d,
                0.32d,
                0.08d,
                10,
                5,
                5,
                2,
                0.05d,
                "skip_to_raw",
                false,
                objectMapper.createObjectNode(),
                Instant.now(),
                true,
                "ready"
        );
    }
}
