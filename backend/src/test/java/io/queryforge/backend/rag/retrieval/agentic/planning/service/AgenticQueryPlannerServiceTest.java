package io.queryforge.backend.rag.retrieval.agentic.planning.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionRequest;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult;
import io.queryforge.backend.rag.provider.chat.dto.ChatTransport;
import io.queryforge.backend.rag.provider.chat.gateway.ChatModelGateway;
import io.queryforge.backend.rag.provider.chat.gateway.HttpChatClient;
import io.queryforge.backend.rag.provider.chat.gateway.SpringAiChatClient;
import io.queryforge.backend.rag.provider.environment.service.RuntimeEnvService;
import io.queryforge.backend.rag.provider.usage.service.LlmUsageService;
import io.queryforge.backend.rag.retrieval.agentic.planning.dto.AgenticPlanningDtos;
import io.queryforge.backend.rag.runtime.configuration.dto.ChatConfigDtos;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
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

    @BeforeEach
    void setUp() {
        plannerService = new AgenticQueryPlannerService(objectMapper, runtimeEnvService,
                new ChatModelGateway(runtimeEnvService, new HttpChatClient(objectMapper), new SpringAiChatClient(),
                        mock(LlmUsageService.class)));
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
                chatModelGateway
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
