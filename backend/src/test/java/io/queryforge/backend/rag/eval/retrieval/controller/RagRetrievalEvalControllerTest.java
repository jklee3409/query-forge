package io.queryforge.backend.rag.eval.retrieval.controller;

import io.queryforge.backend.rag.chat.answer.service.ChatAnswerService;
import io.queryforge.backend.rag.chat.service.RagService;
import io.queryforge.backend.rag.eval.retrieval.dto.RagRetrievalEvalDtos;
import io.queryforge.backend.rag.eval.retrieval.exception.RagRetrievalEvalException;
import io.queryforge.backend.rag.eval.retrieval.service.RagRetrievalEvalService;
import io.queryforge.backend.rag.retrieval.candidate.repository.ChunkRetrievalRepository;
import io.queryforge.backend.rag.retrieval.execution.dto.RagLlmCallCount;
import io.queryforge.backend.rag.retrieval.execution.model.RagPersistPolicy;
import io.queryforge.backend.rag.retrieval.memory.repository.RagMemoryRepository;
import io.queryforge.backend.rag.trace.write.repository.RagTraceRepository;
import io.queryforge.backend.rag.web.advice.RagApiExceptionHandler;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = RagRetrievalEvalController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import(RagApiExceptionHandler.class)
class RagRetrievalEvalControllerTest {

    private static final UUID DOMAIN_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private RagRetrievalEvalService ragRetrievalEvalService;

    @Test
    void retrievalEvalEndpointReturnsServiceResponseAndPassesRequestBody() throws Exception {
        when(ragRetrievalEvalService.evaluate(any())).thenReturn(successResponse());

        mockMvc.perform(post("/api/rag/eval/retrieval")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "domainId": "11111111-1111-1111-1111-111111111111",
                                  "query": "FilterChainProxy order",
                                  "forcedMode": "raw_only",
                                  "topK": 2,
                                  "persistPolicy": "NONE",
                                  "answerGeneration": false,
                                  "includeTrace": false,
                                  "includeScores": true,
                                  "includeMetadata": false
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.domainId").value(DOMAIN_ID.toString()))
                .andExpect(jsonPath("$.query").value("FilterChainProxy order"))
                .andExpect(jsonPath("$.finalQuery").value("FilterChainProxy order"))
                .andExpect(jsonPath("$.forcedMode").value("raw_only"))
                .andExpect(jsonPath("$.selectedMode").value("raw_only"))
                .andExpect(jsonPath("$.retrievedChunkIds").isArray())
                .andExpect(jsonPath("$.retrievedChunkIds[0]").value("chunk-1"))
                .andExpect(jsonPath("$.retrievedChunkIds[1]").value("chunk-2"))
                .andExpect(jsonPath("$.retrievedDocs").isArray())
                .andExpect(jsonPath("$.retrievedDocs[0].chunkId").value("chunk-1"))
                .andExpect(jsonPath("$.retrievedDocs[0].rank").value(1))
                .andExpect(jsonPath("$.retrievedDocs[0].score").value(0.91d))
                .andExpect(jsonPath("$.retrievedDocs[1].rank").value(2))
                .andExpect(jsonPath("$.llmCallCount.answerCalls").value(0))
                .andExpect(jsonPath("$.persisted").value(false))
                .andExpect(jsonPath("$.persistPolicy").value("NONE"))
                .andExpect(jsonPath("$.warnings").isArray())
                .andExpect(jsonPath("$.answer").doesNotExist());

        ArgumentCaptor<RagRetrievalEvalDtos.RagRetrievalEvalRequest> captor =
                ArgumentCaptor.forClass(RagRetrievalEvalDtos.RagRetrievalEvalRequest.class);
        verify(ragRetrievalEvalService).evaluate(captor.capture());
        RagRetrievalEvalDtos.RagRetrievalEvalRequest request = captor.getValue();
        assertThat(request.domainId()).isEqualTo(DOMAIN_ID);
        assertThat(request.query()).isEqualTo("FilterChainProxy order");
        assertThat(request.forcedMode()).isEqualTo("raw_only");
        assertThat(request.topK()).isEqualTo(2);
        assertThat(request.persistPolicy()).isEqualTo(RagPersistPolicy.NONE);
        assertThat(request.answerGeneration()).isFalse();
    }

    @Test
    void missingDomainIdMapsToBadRequestProblemDetail() throws Exception {
        assertEvalProblem(
                """
                        {
                          "query": "FilterChainProxy order",
                          "forcedMode": "raw_only"
                        }
                        """,
                "domainId_required",
                "domainId_required: domainId is required"
        );
    }

    @Test
    void blankQueryMapsToBadRequestProblemDetail() throws Exception {
        assertEvalProblem(
                """
                        {
                          "domainId": "11111111-1111-1111-1111-111111111111",
                          "query": "   ",
                          "forcedMode": "raw_only"
                        }
                        """,
                "query_required",
                "query_required: query must not be blank"
        );
    }

    @Test
    void answerGenerationTrueMapsToBadRequestProblemDetail() throws Exception {
        assertEvalProblem(
                """
                        {
                          "domainId": "11111111-1111-1111-1111-111111111111",
                          "query": "FilterChainProxy order",
                          "forcedMode": "raw_only",
                          "answerGeneration": true
                        }
                        """,
                "unsupported_answer_generation",
                "unsupported_answer_generation: answerGeneration=true is unsupported for retrieval eval"
        );
    }

    @Test
    void onlineQueryPersistPolicyMapsToBadRequestProblemDetail() throws Exception {
        assertEvalProblem(
                """
                        {
                          "domainId": "11111111-1111-1111-1111-111111111111",
                          "query": "FilterChainProxy order",
                          "forcedMode": "raw_only",
                          "persistPolicy": "ONLINE_QUERY"
                        }
                        """,
                "unsupported_persist_policy",
                "unsupported_persist_policy: retrieval eval supports only persistPolicy=NONE"
        );
    }

    @Test
    void traceOnlyPersistPolicyMapsToBadRequestProblemDetail() throws Exception {
        assertEvalProblem(
                """
                        {
                          "domainId": "11111111-1111-1111-1111-111111111111",
                          "query": "FilterChainProxy order",
                          "forcedMode": "raw_only",
                          "persistPolicy": "TRACE_ONLY"
                        }
                        """,
                "unsupported_persist_policy",
                "unsupported_persist_policy: retrieval eval supports only persistPolicy=NONE"
        );
    }

    @Test
    void agenticForcedModePassesToService() throws Exception {
        when(ragRetrievalEvalService.evaluate(any())).thenReturn(successResponse(
                "agentic_multi_query",
                "agentic_multi_query"
        ));

        mockMvc.perform(post("/api/rag/eval/retrieval")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "domainId": "11111111-1111-1111-1111-111111111111",
                                  "query": "FilterChainProxy order",
                                  "forcedMode": "agentic_multi_query"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.forcedMode").value("agentic_multi_query"))
                .andExpect(jsonPath("$.selectedMode").value("agentic_multi_query"))
                .andExpect(jsonPath("$.persistPolicy").value("NONE"));

        ArgumentCaptor<RagRetrievalEvalDtos.RagRetrievalEvalRequest> captor =
                ArgumentCaptor.forClass(RagRetrievalEvalDtos.RagRetrievalEvalRequest.class);
        verify(ragRetrievalEvalService).evaluate(captor.capture());
        assertThat(captor.getValue().forcedMode()).isEqualTo("agentic_multi_query");
    }

    @Test
    void runtimeConfigPassesThroughRequestBody() throws Exception {
        when(ragRetrievalEvalService.evaluate(any())).thenReturn(successResponse());

        mockMvc.perform(post("/api/rag/eval/retrieval")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "domainId": "11111111-1111-1111-1111-111111111111",
                                  "query": "FilterChainProxy order",
                                  "forcedMode": "strategy_router",
                                  "runtimeConfig": {
                                    "router_enabled": true,
                                    "agentic_multi_query_enabled": true,
                                    "retrieval_top_k": 7
                                  }
                                }
                                """))
                .andExpect(status().isOk());

        ArgumentCaptor<RagRetrievalEvalDtos.RagRetrievalEvalRequest> captor =
                ArgumentCaptor.forClass(RagRetrievalEvalDtos.RagRetrievalEvalRequest.class);
        verify(ragRetrievalEvalService).evaluate(captor.capture());
        assertThat(captor.getValue().runtimeConfig().path("router_enabled").asBoolean()).isTrue();
        assertThat(captor.getValue().runtimeConfig().path("agentic_multi_query_enabled").asBoolean()).isTrue();
        assertThat(captor.getValue().runtimeConfig().path("retrieval_top_k").asInt()).isEqualTo(7);
    }

    @Test
    void unknownPersistPolicyIsRejectedDuringRequestDecoding() throws Exception {
        mockMvc.perform(post("/api/rag/eval/retrieval")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"domainId":"%s", "query":"filter chain", "persistPolicy":"UNKNOWN"}
                                """.formatted(DOMAIN_ID)))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(ragRetrievalEvalService);
    }

    @Test
    void unknownForcedModeMapsToBadRequestProblemDetail() throws Exception {
        assertEvalProblem(
                """
                        {
                          "domainId": "11111111-1111-1111-1111-111111111111",
                          "query": "FilterChainProxy order",
                          "forcedMode": "unknown_mode"
                        }
                        """,
                "unsupported_forced_mode",
                "unsupported_forced_mode: forcedMode is not supported for retrieval eval: unknown_mode"
        );
    }

    @Test
    void controllerAndServiceDependencyBoundaryHolds() {
        List<Class<?>> fieldTypes = Arrays.stream(RagRetrievalEvalController.class.getDeclaredFields())
                .map(Field::getType)
                .toList();

        assertThat(fieldTypes).containsExactly(RagRetrievalEvalService.class);
        assertThat(fieldTypes)
                .doesNotContain(RagService.class, ChatAnswerService.class, ChunkRetrievalRepository.class, RagMemoryRepository.class, RagTraceRepository.class);

        List<Class<?>> serviceFieldTypes = Arrays.stream(RagRetrievalEvalService.class.getDeclaredFields())
                .map(Field::getType)
                .toList();
        assertThat(serviceFieldTypes)
                .doesNotContain(RagService.class, ChatAnswerService.class, ChunkRetrievalRepository.class, RagMemoryRepository.class, RagTraceRepository.class);
    }

    private void assertEvalProblem(String requestBody, String code, String message) throws Exception {
        when(ragRetrievalEvalService.evaluate(any())).thenThrow(new RagRetrievalEvalException(code, message));

        mockMvc.perform(post("/api/rag/eval/retrieval")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.title").value("Retrieval eval request rejected"))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.detail").value(message))
                .andExpect(jsonPath("$.code").value(code));
    }

    private RagRetrievalEvalDtos.RagRetrievalEvalResponse successResponse() {
        return successResponse("raw_only", "raw_only");
    }

    private RagRetrievalEvalDtos.RagRetrievalEvalResponse successResponse(String forcedMode, String selectedMode) {
        return new RagRetrievalEvalDtos.RagRetrievalEvalResponse(
                DOMAIN_ID,
                "FilterChainProxy order",
                "FilterChainProxy order",
                forcedMode,
                selectedMode,
                List.of("chunk-1", "chunk-2"),
                List.of(
                        new RagRetrievalEvalDtos.RagRetrievalEvalDoc(
                                "chunk-1",
                                "doc-1",
                                null,
                                "Spring Security filter chain preview",
                                0.91d,
                                1
                        ),
                        new RagRetrievalEvalDtos.RagRetrievalEvalDoc(
                                "chunk-2",
                                "doc-2",
                                null,
                                "Second preview",
                                0.82d,
                                2
                        )
                ),
                null,
                RagLlmCallCount.zero(),
                12L,
                false,
                RagPersistPolicy.NONE,
                List.of(),
                "raw_only".equals(selectedMode)
                        ? null : new RagRetrievalEvalDtos.RagRewriteRule("confidence_delta", 1, 0.05d),
                null
        );
    }
}
