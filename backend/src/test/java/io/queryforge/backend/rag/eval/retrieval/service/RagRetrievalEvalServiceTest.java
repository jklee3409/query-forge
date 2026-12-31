package io.queryforge.backend.rag.eval.retrieval.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.queryforge.backend.admin.console.runtime.service.AdminRuntimeOptionsService;
import io.queryforge.backend.rag.chat.answer.service.ChatAnswerService;
import io.queryforge.backend.rag.chat.service.RagService;
import io.queryforge.backend.rag.eval.retrieval.dto.RagRetrievalEvalDtos;
import io.queryforge.backend.rag.eval.retrieval.exception.RagRetrievalEvalException;
import io.queryforge.backend.rag.provider.chat.dto.ChatTransport;
import io.queryforge.backend.rag.provider.environment.model.RewriteModelSelection;
import io.queryforge.backend.rag.retrieval.agentic.dto.AgenticExecutionDtos;
import io.queryforge.backend.rag.retrieval.agentic.planning.dto.AgenticPlanningDtos;
import io.queryforge.backend.rag.retrieval.agentic.service.AgenticRetrievalService;
import io.queryforge.backend.rag.retrieval.candidate.dto.RetrievalDtos;
import io.queryforge.backend.rag.retrieval.candidate.model.RetrievalDoc;
import io.queryforge.backend.rag.retrieval.candidate.repository.ChunkRetrievalRepository;
import io.queryforge.backend.rag.retrieval.candidate.service.DomainScopedRetrievalService;
import io.queryforge.backend.rag.retrieval.execution.dto.RetrievalExecutionDtos;
import io.queryforge.backend.rag.retrieval.execution.model.RagPersistPolicy;
import io.queryforge.backend.rag.retrieval.execution.service.RagRetrievalExecutionService;
import io.queryforge.backend.rag.retrieval.memory.model.MemoryCandidate;
import io.queryforge.backend.rag.retrieval.memory.repository.RagMemoryRepository;
import io.queryforge.backend.rag.retrieval.rewrite.dto.RewriteDtos;
import io.queryforge.backend.rag.retrieval.routing.dto.QueryRouteDecision;
import io.queryforge.backend.rag.retrieval.routing.model.QueryStrategy;
import io.queryforge.backend.rag.retrieval.routing.service.QueryStrategyRouter;
import io.queryforge.backend.rag.runtime.configuration.dto.ChatConfigDtos;
import io.queryforge.backend.rag.runtime.configuration.service.ChatRuntimeConfigService;
import io.queryforge.backend.rag.runtime.readiness.dto.ChatReadinessDtos;
import io.queryforge.backend.rag.runtime.readiness.service.ChatReadinessService;
import io.queryforge.backend.rag.trace.write.repository.RagTraceRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.lang.reflect.Field;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RagRetrievalEvalServiceTest {

    private static final UUID DOMAIN_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final String QUERY = "FilterChainProxy order";
    private static final String DOMAIN_ID_REQUIRED_MESSAGE = "domainId_required: domainId is required";
    private static final String QUERY_REQUIRED_MESSAGE = "query_required: query must not be blank";
    private static final String UNSUPPORTED_PERSIST_POLICY_MESSAGE =
            "unsupported_persist_policy: retrieval eval supports only persistPolicy=NONE";
    private static final String UNSUPPORTED_ANSWER_GENERATION_MESSAGE =
            "unsupported_answer_generation: answerGeneration=true is unsupported for retrieval eval";
    private static final String UNSUPPORTED_FORCED_MODE_MESSAGE =
            "unsupported_forced_mode: forcedMode is not supported for retrieval eval: unknown_mode";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final RetrievalDtos.RetrievalRuntime retrievalRuntime =
            new RetrievalDtos.RetrievalRuntime(
                    "local",
                    "intfloat/multilingual-e5-small",
                    "dense_only",
                    20,
                    1.0d,
                    0.0d,
                    0.0d
            );

    @Mock
    private ChatRuntimeConfigService chatRuntimeConfigService;
    @Mock
    private ChatReadinessService chatReadinessService;
    @Mock
    private DomainScopedRetrievalService domainScopedRetrievalService;
    @Mock
    private QueryStrategyRouter queryStrategyRouter;
    @Mock
    private RagRetrievalExecutionService ragRetrievalExecutionService;
    @Mock
    private AgenticRetrievalService agenticRetrievalService;
    @Mock
    private AdminRuntimeOptionsService runtimeOptionsService;

    private RagRetrievalEvalService service;

    @BeforeEach
    void setUp() {
        service = new RagRetrievalEvalService(
                chatRuntimeConfigService,
                chatReadinessService,
                domainScopedRetrievalService,
                queryStrategyRouter,
                ragRetrievalExecutionService,
                agenticRetrievalService,
                objectMapper,
                new EvalRuntimeConfigService(objectMapper, runtimeOptionsService)
        );
    }

    @Test
    void officialRawOnlyKeepsOrderedChunksAndSkipsRewrite() {
        givenOfficialRuntime();
        var raw = retrieval(QUERY, List.of(doc("second", .8), doc("first", .6)), .4);
        when(ragRetrievalExecutionService.executeRawRetrieval(any(), eq(0.0d))).thenReturn(raw);

        var response = service.execute(officialRequest("raw_only", objectMapper.createObjectNode()
                .put("llm_rewrite_model", "unused-model")
                .put("source_gating_batch_id", "unused-snapshot")));

        assertThat(response.retrievedChunkIds()).containsExactly("second", "first");
        assertThat(response.rewriteRule()).isNull();
        assertThat(response.persisted()).isFalse();
        assertThat(response.persistPolicy()).isEqualTo(RagPersistPolicy.NONE);
        assertThat(response.trace().retrievalTrace().path("evalPolicyVersion").asInt()).isEqualTo(2);
        assertThat(response.trace().retrievalTrace().path("generation").isNull()).isTrue();
        var snapshot = response.trace().retrievalTrace().path("snapshot");
        assertThat(snapshot.path("sourceGatingBatchIds")).isEqualTo(objectMapper.createArrayNode());
        assertThat(snapshot.path("sourceGatingRunIds")).isEqualTo(objectMapper.createArrayNode());
        verify(ragRetrievalExecutionService, never()).executeObservedRewrite(any(), any());
        verifyNoInteractions(runtimeOptionsService);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"batch-only", "run-only"})
    void officialRewriteRequiresExplicitBatchAndRun(String identity) {
        when(chatRuntimeConfigService.getConfig(DOMAIN_ID)).thenReturn(config());
        var runtime = objectMapper.createObjectNode();
        if ("batch-only".equals(identity)) {
            runtime.put("source_gating_batch_id", UUID.randomUUID().toString());
        } else if ("run-only".equals(identity)) {
            runtime.put("source_gating_run_id", UUID.randomUUID().toString());
        } else if (identity != null) {
            runtime.putArray("source_gating_batch_ids");
            runtime.putArray("source_gating_run_ids");
        }

        assertEvalError(officialRequest("selective_rewrite", runtime),
                "invalid_eval_snapshot", "official rewrite evaluation requires explicit gating batch and run identifiers");
        verifyNoInteractions(chatReadinessService, domainScopedRetrievalService, ragRetrievalExecutionService);
    }

    @Test
    void officialRewriteRejectsUnreadySnapshotBeforeEmbedding() {
        when(chatRuntimeConfigService.getConfig(DOMAIN_ID)).thenReturn(config());
        var unready = mock(ChatReadinessDtos.ChatDomainReadinessResponse.class);
        when(unready.activeConfigPresent()).thenReturn(true);
        String reason = "config source_gating_run_ids do not match selected snapshots";
        when(unready.blockingReasons()).thenReturn(List.of(reason));
        when(chatReadinessService.evaluateReadiness(any())).thenReturn(unready);

        assertEvalError(officialRequest("selective_rewrite", explicitSnapshot()),
                "eval_snapshot_not_ready", reason);
        verifyNoInteractions(domainScopedRetrievalService, ragRetrievalExecutionService);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void officialSelectiveUsesSharedDecisionAndAppliedSnapshot(boolean candidateImproves) {
        givenOfficialRuntime();
        givenMemoryCandidates(List.of());
        var raw = retrieval(QUERY, List.of(doc("raw", .8)), .4);
        double score = candidateImproves ? .8 : .4;
        var candidate = candidate("rewritten", List.of(doc("rewrite", .9)), score);
        when(ragRetrievalExecutionService.executeRawRetrieval(any(), eq(0.0d))).thenReturn(raw);
        var generation = new RewriteDtos.CandidateGeneration(
                List.of(), new RewriteDtos.GenerationDiagnostics(true, true, false, 1,
                "prompt.md", "openai", "actual-model", ChatTransport.SPRING_AI, null, null, null, 3), objectMapper.createArrayNode()
        );
        var rewriteModel = new RewriteModelSelection("openai", "gpt-4.1-mini");
        when(runtimeOptionsService.resolveRewriteModel(eq(rewriteModel.model()), isNull())).thenReturn(rewriteModel);
        when(ragRetrievalExecutionService.executeObservedRewrite(any(), eq(rewriteModel))).thenReturn(
                new RagRetrievalExecutionService.ObservedRewrite(new RetrievalExecutionDtos.RewriteExecutionResult(
                        List.of(candidate), false, 9
                ), generation)
        );
        UUID batch = UUID.randomUUID();
        UUID run = UUID.randomUUID();
        var runtime = objectMapper.createObjectNode()
                .put("source_gating_batch_id", batch.toString())
                .put("source_gating_run_id", run.toString())
                .put("llm_model", "gemini-2.5-flash-lite")
                .put("llm_rewrite_model", rewriteModel.model())
                .put("rewrite_anchor_injection_enabled", false);

        var response = service.execute(officialRequest("selective_rewrite", runtime));

        assertThat(response.selectedMode()).isEqualTo("selective_rewrite");
        assertThat(response.retrievedChunkIds()).containsExactly(candidateImproves ? "rewrite" : "raw");
        assertThat(response.finalQuery()).isEqualTo(candidateImproves ? "rewritten" : QUERY);
        assertThat(response.rewriteRule().name()).isEqualTo("confidence_delta");
        assertThat(response.rewriteRule().threshold()).isEqualTo(config().rewriteThreshold());
        var trace = response.trace().retrievalTrace();
        assertThat(trace.path("rewriteApplied").asBoolean()).isEqualTo(candidateImproves);
        assertThat(trace.path("decisionReason").asText()).isEqualTo(
                candidateImproves ? "delta_above_threshold" : "delta_below_threshold"
        );
        assertThat(trace.path("snapshot").path("sourceGatingBatchIds").get(0).asText()).isEqualTo(batch.toString());
        assertThat(trace.path("snapshot").path("sourceGatingRunIds").get(0).asText()).isEqualTo(run.toString());
        assertThat(trace.path("rawRetrievedChunkIds").get(0).asText()).isEqualTo("raw");
        assertThat(trace.path("anchorInjectionEnabled").asBoolean()).isFalse();
        assertThat(trace.path("generation").path("model").asText()).isEqualTo("actual-model");
        assertThat(trace.path("generation").path("transport").asText()).isEqualTo("spring_ai");
        var captor = ArgumentCaptor.forClass(ChatConfigDtos.ChatRuntimeConfigResponse.class);
        verify(chatReadinessService).evaluateReadiness(captor.capture());
        assertThat(captor.getValue().sourceGatingBatchIds()).containsExactly(batch);
        assertThat(captor.getValue().sourceGatingRunIds()).containsExactly(run);
        verify(domainScopedRetrievalService).findMemoryCandidates(
                eq(QUERY), eq("embedding"), anyInt(), anyString(), eq(DOMAIN_ID),
                anyList(), eq(List.of(run)), eq(List.of(batch)), eq(retrievalRuntime)
        );
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void officialSelectiveKeepsRawWhenGenerationFailedOrWasUnavailable(boolean attempted) {
        givenOfficialRuntime();
        givenMemoryCandidates(List.of());
        when(ragRetrievalExecutionService.executeRawRetrieval(any(), eq(0.0d)))
                .thenReturn(retrieval(QUERY, List.of(doc("raw", .8)), .4));
        var generation = new RewriteDtos.CandidateGeneration(
                List.of(new RewriteDtos.CandidateTemplate("heuristic", "guessed")),
                new RewriteDtos.GenerationDiagnostics(attempted, false, true, attempted ? 1 : 0,
                        "prompt.md", null, null, attempted ? ChatTransport.HTTP : null,
                        attempted ? "provider_response_unusable" : "provider_unavailable",
                        attempted ? "HTTP_STATUS" : "CONFIGURATION", attempted ? 402 : null, 3),
                null
        );
        when(ragRetrievalExecutionService.executeObservedRewrite(any(), isNull())).thenReturn(
                new RagRetrievalExecutionService.ObservedRewrite(new RetrievalExecutionDtos.RewriteExecutionResult(
                        List.of(), true, 9
                ), generation)
        );

        var response = service.execute(officialRequest("anchor_aware_rewrite", explicitSnapshot()));

        assertThat(response.retrievedChunkIds()).containsExactly("raw");
        assertThat(response.finalQuery()).isEqualTo(QUERY);
        var trace = response.trace().retrievalTrace();
        assertThat(trace.path("rewriteApplied").asBoolean()).isFalse();
        assertThat(trace.path("decisionReason").asText()).isEqualTo(attempted ? "rewrite_failed" : "rewrite_unavailable");
        assertThat(trace.path("generation").path("attempted").asBoolean()).isEqualTo(attempted);
        assertThat(trace.path("generation").path("transport").textValue()).isEqualTo(attempted ? "http" : null);
        assertThat(trace.path("bestCandidateConfidence").isNull()).isTrue();
        assertThat(response.llmCallCount().rewriteCalls()).isEqualTo(attempted ? 1 : 0);
    }

    @ParameterizedTest
    @CsvSource({
            "selective_rewrite,    false, false, false",
            "selective_rewrite,    true,  false, true",
            "anchor_aware_rewrite, false, false, true",
            "selective_rewrite,    false, true,  false",
            "selective_rewrite,    true,  true,  true",
            "anchor_aware_rewrite, false, true,  true"
    })
    void usesAnchorsWhenTheRunOrTheModeAsksForThem(
            String mode, boolean runSetting, boolean official, boolean expected) {
        givenMemoryCandidates(List.of(memory()));
        var runtime = explicitSnapshot().put("rewrite_anchor_injection_enabled", runSetting);

        var response = service.execute(rewriteRequest(mode, runtime, official));

        assertThat(capturedRewrite(official).anchorInjectionEnabled()).isEqualTo(expected);
        assertThat(response.condition().anchors()).isEqualTo(expected);
        assertThat(response.condition().memory()).isTrue();
        assertThat(response.condition().memoryCount()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rewritesWithoutMemoryWhenTheRunTurnsItOff(boolean official) {
        var runtime = objectMapper.createObjectNode()
                .put("rewrite_memory_enabled", false)
                .put("rewrite_anchor_injection_enabled", true);

        var response = service.execute(rewriteRequest("selective_rewrite", runtime, official));

        assertThat(capturedRewrite(official).memoryCandidates()).isEmpty();
        assertThat(capturedRewrite(official).anchorInjectionEnabled()).isFalse();
        verify(domainScopedRetrievalService, never())
                .findMemoryCandidates(any(), any(), anyInt(), any(), any(), any());
        var condition = response.condition();
        assertThat(condition.rewrite()).isTrue();
        assertThat(condition.memory()).isFalse();
        assertThat(condition.memoryCount()).isZero();
        assertThat(condition.anchors()).isFalse();
        assertThat(condition.sourceGatingBatchIds()).isEmpty();
        assertThat(condition.rewriteModel()).isEqualTo("openai:actual-model");
        assertThat(condition.embeddingModel()).isEqualTo("intfloat/multilingual-e5-small");
        assertThat(response.llmCallCount().rewriteCalls()).isEqualTo(1);
    }

    @Test
    void officialRewriteWithoutMemoryStillNeedsItsPrompt() {
        when(chatRuntimeConfigService.getConfig(DOMAIN_ID)).thenReturn(config());
        when(chatReadinessService.evaluateReadiness(any())).thenReturn(readiness(false));

        assertEvalError(officialRequest("selective_rewrite",
                        objectMapper.createObjectNode().put("rewrite_memory_enabled", false)),
                "eval_rewrite_not_ready", "active rewrite prompt binding is missing or inactive");
        verifyNoInteractions(domainScopedRetrievalService, ragRetrievalExecutionService);
    }

    @ParameterizedTest
    @CsvSource({"anchor_aware_rewrite, false", "strategy_router, false", "agentic_multi_query, false",
            "selective_rewrite, no"})
    void rejectsAConditionThatCannotRunWithoutMemory(String mode, String value) {
        var runtime = objectMapper.createObjectNode();
        if ("false".equals(value)) {
            runtime.put("rewrite_memory_enabled", false);
        } else {
            runtime.put("rewrite_memory_enabled", value);
        }
        when(chatRuntimeConfigService.getConfig(DOMAIN_ID)).thenReturn(config());

        assertEvalError(rewriteRequest(mode, runtime), "unsupported_rewrite_condition",
                "rewrite_memory_enabled must be a boolean, and false needs forcedMode selective_rewrite "
                        + "without rewrite_rule legacy_best_candidate");
        verifyNoInteractions(domainScopedRetrievalService, ragRetrievalExecutionService);
    }

    @Test
    void reportsThatARawSearchUsedNoRewriteConditions() {
        givenRuntime();
        when(domainScopedRetrievalService.embeddingLiteral(QUERY, retrievalRuntime)).thenReturn("embedding");
        when(ragRetrievalExecutionService.executeRawOnly(any())).thenReturn(rawResult(QUERY, List.of(doc("raw", .8))));

        var condition = service.execute(request("raw_only", null, null)).condition();

        assertThat(condition.rewrite()).isFalse();
        assertThat(condition.memory()).isFalse();
        assertThat(condition.anchors()).isFalse();
        assertThat(condition.sourceGatingBatchIds()).isEmpty();
        assertThat(condition.rewriteModel()).isNull();
        assertThat(condition.retrieverMode()).isEqualTo("dense_only");
    }

    private RagRetrievalEvalDtos.RagRetrievalEvalRequest rewriteRequest(String mode, ObjectNode runtime) {
        return new RagRetrievalEvalDtos.RagRetrievalEvalRequest(
                DOMAIN_ID, QUERY, mode, null, null, null, true, true, false, runtime
        );
    }

    private RagRetrievalEvalDtos.RagRetrievalEvalRequest rewriteRequest(
            String mode, ObjectNode runtime, boolean official) {
        when(chatRuntimeConfigService.getConfig(DOMAIN_ID)).thenReturn(config());
        when(chatReadinessService.evaluateReadiness(any())).thenReturn(readiness());
        when(domainScopedRetrievalService.retrievalRuntime(any())).thenReturn(retrievalRuntime);
        when(domainScopedRetrievalService.embeddingLiteral(QUERY, retrievalRuntime)).thenReturn("embedding");
        givenRaw(0.4d);
        var rewrite = generated(rewriteResult("rewritten", List.of(doc("rewrite", .9)), false));
        if (official) {
            when(ragRetrievalExecutionService.executeObservedRewrite(any(), isNull())).thenReturn(rewrite);
            return officialRequest(mode, runtime);
        }
        when(ragRetrievalExecutionService.executeRewriteWithGeneration(any(), isNull())).thenReturn(rewrite);
        return rewriteRequest(mode, runtime);
    }

    private RetrievalExecutionDtos.RewriteExecutionRequest capturedRewrite(boolean official) {
        var captor = ArgumentCaptor.forClass(RetrievalExecutionDtos.RewriteExecutionRequest.class);
        if (official) {
            verify(ragRetrievalExecutionService).executeObservedRewrite(captor.capture(), isNull());
        } else {
            verify(ragRetrievalExecutionService).executeRewriteWithGeneration(captor.capture(), isNull());
        }
        return captor.getValue();
    }

    private RagRetrievalExecutionService.ObservedRewrite generated(
            RetrievalExecutionDtos.RewriteExecutionResult execution) {
        return new RagRetrievalExecutionService.ObservedRewrite(execution, new RewriteDtos.CandidateGeneration(
                List.of(), new RewriteDtos.GenerationDiagnostics(true, true, false, 1, "prompt.md", "openai",
                "actual-model", ChatTransport.HTTP, null, null, null, 3), objectMapper.createArrayNode()));
    }

    private void givenOfficialRuntime() {
        when(chatRuntimeConfigService.getConfig(DOMAIN_ID)).thenReturn(config());
        when(chatReadinessService.evaluateReadiness(any())).thenReturn(readiness());
        when(domainScopedRetrievalService.retrievalRuntime(any())).thenReturn(retrievalRuntime);
        when(domainScopedRetrievalService.embeddingLiteral(QUERY, retrievalRuntime)).thenReturn("embedding");
    }

    private RagRetrievalEvalDtos.RagRetrievalEvalRequest officialRequest(String mode, ObjectNode runtime) {
        runtime.put("eval_policy_version", 2);
        return new RagRetrievalEvalDtos.RagRetrievalEvalRequest(
                DOMAIN_ID, QUERY, mode, null, null, null, true, true, false, runtime
        );
    }

    private ObjectNode explicitSnapshot() {
        return objectMapper.createObjectNode()
                .put("source_gating_batch_id", UUID.randomUUID().toString())
                .put("source_gating_run_id", UUID.randomUUID().toString());
    }

    @Test
    void requestDefaultsPersistPolicyToNone() {
        RagRetrievalEvalDtos.RagRetrievalEvalRequest request = request(null, null, null);

        assertThat(request.persistPolicy()).isEqualTo(RagPersistPolicy.NONE);
        assertThat(request.forcedMode()).isEqualTo("strategy_router");
    }

    @Test
    void requestDefaultsAnswerGenerationToFalse() {
        RagRetrievalEvalDtos.RagRetrievalEvalRequest request = request(null, null, null);

        assertThat(request.answerGeneration()).isFalse();
    }

    @Test
    void answerGenerationTrueRejectsRequest() {
        RagRetrievalEvalDtos.RagRetrievalEvalRequest request = request("raw_only", RagPersistPolicy.NONE, true);

        assertEvalError(
                request,
                "unsupported_answer_generation",
                UNSUPPORTED_ANSWER_GENERATION_MESSAGE
        );
    }

    @Test
    void onlineQueryPersistPolicyRejectsRequest() {
        RagRetrievalEvalDtos.RagRetrievalEvalRequest request = request("raw_only", RagPersistPolicy.ONLINE_QUERY, false);

        assertEvalError(
                request,
                "unsupported_persist_policy",
                UNSUPPORTED_PERSIST_POLICY_MESSAGE
        );
    }

    @Test
    void traceOnlyPersistPolicyRejectsRequest() {
        RagRetrievalEvalDtos.RagRetrievalEvalRequest request = request("raw_only", RagPersistPolicy.TRACE_ONLY, false);

        assertEvalError(
                request,
                "unsupported_persist_policy",
                UNSUPPORTED_PERSIST_POLICY_MESSAGE
        );
    }

    @Test
    void missingDomainIdRejectsRequest() {
        RagRetrievalEvalDtos.RagRetrievalEvalRequest request = new RagRetrievalEvalDtos.RagRetrievalEvalRequest(
                null,
                QUERY,
                "raw_only",
                null,
                RagPersistPolicy.NONE,
                false,
                false,
                true,
                false
        );

        assertEvalError(request, "domainId_required", DOMAIN_ID_REQUIRED_MESSAGE);
    }

    @Test
    void blankQueryRejectsRequest() {
        RagRetrievalEvalDtos.RagRetrievalEvalRequest request = new RagRetrievalEvalDtos.RagRetrievalEvalRequest(
                DOMAIN_ID,
                "  ",
                "raw_only",
                null,
                RagPersistPolicy.NONE,
                false,
                false,
                true,
                false
        );

        assertEvalError(request, "query_required", QUERY_REQUIRED_MESSAGE);
    }

    @Test
    void unknownForcedModeRejectsRequestWithFixedErrorCode() {
        RagRetrievalEvalDtos.RagRetrievalEvalRequest request = request("unknown_mode", null, null);

        assertEvalError(
                request,
                "unsupported_forced_mode",
                UNSUPPORTED_FORCED_MODE_MESSAGE
        );
    }

    @Test
    void rawOnlyCallsExecutionServiceAndReturnsRetrievedChunkIds() {
        givenRuntime();
        List<RetrievalDoc> docs = List.of(doc("chunk-1", 0.91d), doc("chunk-2", 0.82d));
        when(domainScopedRetrievalService.embeddingLiteral(QUERY, retrievalRuntime)).thenReturn("embedding");
        when(ragRetrievalExecutionService.executeRawOnly(any()))
                .thenReturn(rawResult(QUERY, docs));

        RagRetrievalEvalDtos.RagRetrievalEvalResponse response = service.execute(request("raw_only", null, null));

        ArgumentCaptor<RetrievalExecutionDtos.RawRetrievalRequest> captor =
                ArgumentCaptor.forClass(RetrievalExecutionDtos.RawRetrievalRequest.class);
        verify(ragRetrievalExecutionService).executeRawOnly(captor.capture());
        assertThat(captor.getValue().originalQuery()).isEqualTo(QUERY);
        assertThat(captor.getValue().queryEmbeddingLiteral()).isEqualTo("embedding");
        assertThat(captor.getValue().domainId()).isEqualTo(DOMAIN_ID);
        assertThat(captor.getValue().retrievalTopK()).isEqualTo(3);
        assertThat(captor.getValue().rerankTopN()).isEqualTo(3);
        assertThat(response.selectedMode()).isEqualTo("raw_only");
        assertThat(response.retrievedChunkIds()).containsExactly("chunk-1", "chunk-2");
        assertThat(response.retrievedDocs()).extracting(RagRetrievalEvalDtos.RagRetrievalEvalDoc::rank)
                .containsExactly(1, 2);
        assertThat(response.warnings()).isEmpty();
        assertThat(response.persisted()).isFalse();
        assertThat(response.persistPolicy()).isEqualTo(RagPersistPolicy.NONE);
        verify(ragRetrievalExecutionService, never()).executeRewriteWithGeneration(any(), isNull());
    }

    @Test
    void agenticExecutesWithRecordedRerankLimitAndRewriteSettingsWhenTopKIsPresent() {
        givenRuntime();
        givenMemoryCandidates(List.of());
        when(agenticRetrievalService.execute(any(), isNull())).thenReturn(agenticResult(List.of(doc("chunk", 0.91d))));
        var experimentConfig = objectMapper.createObjectNode()
                .put("retrieval_top_k", 12)
                .put("rerank_top_n", 4)
                .put("memory_top_n", 2)
                .put("rewrite_candidate_count", 1)
                .put("rewrite_threshold", 0.25d);

        service.execute(new RagRetrievalEvalDtos.RagRetrievalEvalRequest(
                DOMAIN_ID, QUERY, "agentic_multi_query", 12, null, null, null, null, null, experimentConfig
        ));

        var captor = ArgumentCaptor.forClass(AgenticExecutionDtos.AgenticExecutionRequest.class);
        verify(agenticRetrievalService).execute(captor.capture(), isNull());
        var execution = captor.getValue();
        assertThat(execution.settings().retrievalTopK()).isEqualTo(12);
        assertThat(execution.settings().rerankTopN()).isEqualTo(4);
        assertThat(execution.settings().memoryTopN()).isEqualTo(2);
        assertThat(execution.settings().rewriteCandidateCount()).isEqualTo(1);
        assertThat(execution.settings().rewriteThreshold()).isEqualTo(0.25d);
        assertThat(execution.persistPolicy()).isEqualTo(RagPersistPolicy.NONE);
        verify(domainScopedRetrievalService).findMemoryCandidates(
                eq(QUERY), eq("embedding"), eq(2), anyString(), eq(DOMAIN_ID),
                anyList(), anyList(), anyList(), eq(retrievalRuntime)
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"omitted", "null", "empty"})
    void singularSnapshotOverrideKeepsActiveListsAndPreservesFalseAndEmptyOverrides(String listInput) throws Exception {
        givenRuntime();
        var base = config();
        UUID requestedBatch = UUID.randomUUID();
        UUID requestedRun = UUID.randomUUID();
        var runtime = (ObjectNode) objectMapper.readTree("""
                {
                  "source_gating_batch_id": "%s",
                  "source_gating_run_id": "%s",
                  "generationStrategies": [],
                  "routerEnabled": false,
                  "readyForRewrite": false,
                  "rewriteAnchorInjectionEnabled": false,
                  "retrievalTopK": null,
                  "retrieval_top_k": 8,
                  "rerank_top_n": null
                }
                """.formatted(requestedBatch, requestedRun));
        if ("null".equals(listInput)) {
            runtime.putNull("source_gating_batch_ids");
            runtime.putNull("source_gating_run_ids");
        } else if ("empty".equals(listInput)) {
            runtime.putArray("source_gating_batch_ids");
            runtime.putArray("source_gating_run_ids");
        }
        var expectedBatchIds = "empty".equals(listInput) ? List.of(requestedBatch) : base.sourceGatingBatchIds();
        var expectedRunIds = "empty".equals(listInput) ? List.of(requestedRun) : base.sourceGatingRunIds();
        givenMemoryCandidates(List.of());
        when(agenticRetrievalService.execute(any(), isNull())).thenReturn(agenticResult(List.of(doc("chunk", 0.91d))));

        service.execute(new RagRetrievalEvalDtos.RagRetrievalEvalRequest(
                DOMAIN_ID, QUERY, "agentic_multi_query", null, null, null, null, null, null, runtime
        ));

        var captor = ArgumentCaptor.forClass(AgenticExecutionDtos.AgenticExecutionRequest.class);
        verify(agenticRetrievalService).execute(captor.capture(), isNull());
        var execution = captor.getValue();
        assertThat(execution.config().sourceGatingBatchId()).isEqualTo(requestedBatch);
        assertThat(execution.config().sourceGatingRunId()).isEqualTo(requestedRun);
        assertThat(execution.config().sourceGatingBatchIds()).isEqualTo(expectedBatchIds);
        assertThat(execution.config().sourceGatingRunIds()).isEqualTo(expectedRunIds);
        assertThat(execution.config().generationStrategies()).isEmpty();
        assertThat(execution.config().routerEnabled()).isFalse();
        assertThat(execution.config().rewriteAnchorInjectionEnabled()).isFalse();
        assertThat(execution.readiness().readyForRewrite()).isFalse();
        assertThat(execution.settings().retrievalTopK()).isEqualTo(8);
        assertThat(execution.settings().rerankTopN()).isEqualTo(5);
        assertThat(execution.maxSubqueries()).isEqualTo(4);
        assertThat(execution.rrfK()).isEqualTo(60);
        verify(domainScopedRetrievalService).findMemoryCandidates(
                eq(QUERY), eq("embedding"), eq(5), eq("full_gating"), eq(DOMAIN_ID),
                eq(List.of()), eq(expectedRunIds), eq(expectedBatchIds), eq(retrievalRuntime)
        );
    }

    @Test
    void rejectsOutOfRangeExecutionSettingsBeforeRetrieval() {
        ChatConfigDtos.ChatRuntimeConfigResponse config = config();
        when(chatRuntimeConfigService.getConfig(DOMAIN_ID)).thenReturn(config);
        when(chatReadinessService.evaluateReadiness(config)).thenReturn(readiness());
        var experimentConfig = objectMapper.createObjectNode().put("rewrite_candidate_count", 3);

        assertThatThrownBy(() -> service.execute(new RagRetrievalEvalDtos.RagRetrievalEvalRequest(
                DOMAIN_ID, QUERY, "selective_rewrite", null, null, null, null, null, null, experimentConfig
        )))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("rewriteCandidateCount must be between 1 and 2");
        verify(ragRetrievalExecutionService, never()).executeRewriteWithGeneration(any(), isNull());
    }

    @Test
    void retrievedChunkIdsPreserveResultOrderAndDuplicates() {
        givenRuntime();
        List<RetrievalDoc> docs = List.of(
                doc("chunk-b", 0.91d),
                doc("chunk-a", 0.82d),
                doc("chunk-b", 0.71d)
        );
        when(domainScopedRetrievalService.embeddingLiteral(QUERY, retrievalRuntime)).thenReturn("embedding");
        when(ragRetrievalExecutionService.executeRawOnly(any()))
                .thenReturn(rawResult(QUERY, docs));

        RagRetrievalEvalDtos.RagRetrievalEvalResponse response = service.execute(request("raw_only", null, null));

        assertThat(response.retrievedChunkIds()).containsExactly("chunk-b", "chunk-a", "chunk-b");
    }

    @Test
    void retrievedDocsRankIsOneBased() {
        givenRuntime();
        List<RetrievalDoc> docs = List.of(
                doc("chunk-1", 0.91d),
                doc("chunk-2", 0.82d),
                doc("chunk-3", 0.73d)
        );
        when(domainScopedRetrievalService.embeddingLiteral(QUERY, retrievalRuntime)).thenReturn("embedding");
        when(ragRetrievalExecutionService.executeRawOnly(any()))
                .thenReturn(rawResult(QUERY, docs));

        RagRetrievalEvalDtos.RagRetrievalEvalResponse response = service.execute(request("raw_only", null, null));

        assertThat(response.retrievedDocs())
                .extracting(RagRetrievalEvalDtos.RagRetrievalEvalDoc::rank)
                .containsExactly(1, 2, 3);
    }

    @Test
    void contentPreviewIsTruncatedAndDoesNotExposeFullContent() {
        givenRuntime();
        String fullContent = "x".repeat(280);
        when(domainScopedRetrievalService.embeddingLiteral(QUERY, retrievalRuntime)).thenReturn("embedding");
        when(ragRetrievalExecutionService.executeRawOnly(any()))
                .thenReturn(rawResult(QUERY, List.of(doc("chunk-long", 0.91d, fullContent))));

        RagRetrievalEvalDtos.RagRetrievalEvalResponse response = service.execute(request("raw_only", null, null));

        String preview = response.retrievedDocs().getFirst().contentPreview();
        assertThat(preview).hasSize(240);
        assertThat(preview).endsWith("...");
        assertThat(preview).isNotEqualTo(fullContent);
    }

    @Test
    void finalQueryFallsBackToOriginalQueryWhenExecutionFinalQueryIsNull() {
        givenRuntime();
        when(domainScopedRetrievalService.embeddingLiteral(QUERY, retrievalRuntime)).thenReturn("embedding");
        when(ragRetrievalExecutionService.executeRawOnly(any()))
                .thenReturn(rawResult(QUERY, null, List.of(doc("chunk-1", 0.91d))));

        RagRetrievalEvalDtos.RagRetrievalEvalResponse response = service.execute(request("raw_only", null, null));

        assertThat(response.finalQuery()).isEqualTo(QUERY);
    }

    @Test
    void includeScoresFalseNullsDocumentScores() {
        givenRuntime();
        when(domainScopedRetrievalService.embeddingLiteral(QUERY, retrievalRuntime)).thenReturn("embedding");
        when(ragRetrievalExecutionService.executeRawOnly(any()))
                .thenReturn(rawResult(QUERY, List.of(doc("chunk-1", 0.91d), doc("chunk-2", 0.82d))));

        RagRetrievalEvalDtos.RagRetrievalEvalResponse response = service.execute(request(
                "raw_only",
                RagPersistPolicy.NONE,
                false,
                false,
                false,
                false
        ));

        assertThat(response.retrievedDocs())
                .extracting(RagRetrievalEvalDtos.RagRetrievalEvalDoc::score)
                .containsOnlyNulls();
    }

    @Test
    void includeTraceTrueReturnsMinimalTrace() {
        givenRuntime();
        when(domainScopedRetrievalService.embeddingLiteral(QUERY, retrievalRuntime)).thenReturn("embedding");
        when(ragRetrievalExecutionService.executeRawOnly(any()))
                .thenReturn(rawResult(QUERY, List.of(doc("chunk-1", 0.91d))));

        RagRetrievalEvalDtos.RagRetrievalEvalResponse response = service.execute(request(
                "raw_only",
                RagPersistPolicy.NONE,
                false,
                true,
                true,
                false
        ));

        assertThat(response.trace()).isNotNull();
        assertThat(response.trace().routeDecision()).isNull();
        assertThat(response.trace().retrievalTrace().path("selectedMode").asText()).isEqualTo("raw_only");
        assertThat(response.trace().retrievalTrace().path("retrievedChunkIds").get(0).asText()).isEqualTo("chunk-1");
    }

    @Test
    void includeMetadataTrueAddsReservedWarning() {
        givenRuntime();
        when(domainScopedRetrievalService.embeddingLiteral(QUERY, retrievalRuntime)).thenReturn("embedding");
        when(ragRetrievalExecutionService.executeRawOnly(any()))
                .thenReturn(rawResult(QUERY, List.of(doc("chunk-1", 0.91d))));

        RagRetrievalEvalDtos.RagRetrievalEvalResponse response = service.execute(request(
                "raw_only",
                RagPersistPolicy.NONE,
                false,
                false,
                true,
                true
        ));

        assertThat(response.warnings())
                .containsExactly("includeMetadata is accepted but detailed document metadata is not exposed in Phase 7C");
    }

    @Test
    void selectiveRewriteCallsExecutionService() {
        givenRuntime();
        List<MemoryCandidate> memories = List.of(memory());
        List<RetrievalDoc> docs = List.of(doc("chunk-selective", 0.93d));
        givenMemoryCandidates(memories);
        when(ragRetrievalExecutionService.executeRewriteWithGeneration(any(), isNull()))
                .thenReturn(generated(rewriteResult("rewritten query", docs, false)));
        givenRaw(0.4d);

        RagRetrievalEvalDtos.RagRetrievalEvalResponse response = service.execute(request("selective_rewrite", null, null));

        ArgumentCaptor<RetrievalExecutionDtos.RewriteExecutionRequest> captor =
                ArgumentCaptor.forClass(RetrievalExecutionDtos.RewriteExecutionRequest.class);
        verify(ragRetrievalExecutionService).executeRewriteWithGeneration(captor.capture(), isNull());
        assertThat(captor.getValue().rawQuery()).isEqualTo(QUERY);
        assertThat(captor.getValue().memoryCandidates()).isEqualTo(memories);
        assertThat(captor.getValue().domainId()).isEqualTo(DOMAIN_ID);
        assertThat(response.selectedMode()).isEqualTo("selective_rewrite");
        assertThat(response.finalQuery()).isEqualTo("rewritten query");
        assertThat(response.retrievedChunkIds()).containsExactly("chunk-selective");
        verify(ragRetrievalExecutionService, never()).executeRawOnly(any());
        assertThat(response.persisted()).isFalse();
        assertThat(response.persistPolicy()).isEqualTo(RagPersistPolicy.NONE);
    }

    @ParameterizedTest
    @CsvSource({
            "0.84, true,  delta_above_threshold",
            "0.60, false, delta_below_threshold",
            "0.30, false, delta_below_threshold"
    })
    void keepsTheOriginalQuestionUnlessTheCandidateIsBetterByTheThreshold(
            double candidateConfidence, boolean adopted, String reason) {
        givenRuntime();
        givenMemoryCandidates(List.of());
        givenRaw(0.4d);
        when(ragRetrievalExecutionService.executeRewriteWithGeneration(any(), isNull())).thenReturn(generated(
                new RetrievalExecutionDtos.RewriteExecutionResult(List.of(
                        candidate("rewritten", List.of(doc("rewrite", 0.9d)), candidateConfidence)), false, 12L)));

        var response = service.execute(request("selective_rewrite", null, null, true, true, false));

        assertThat(response.finalQuery()).isEqualTo(adopted ? "rewritten" : QUERY);
        assertThat(response.retrievedChunkIds()).containsExactly(adopted ? "rewrite" : "raw");
        assertThat(response.rewriteRule()).isEqualTo(
                new RagRetrievalEvalDtos.RagRewriteRule("confidence_delta", 1, config().rewriteThreshold()));
        assertThat(response.trace().retrievalTrace().path("rewriteApplied").asBoolean()).isEqualTo(adopted);
        assertThat(response.trace().retrievalTrace().path("decisionReason").asText()).isEqualTo(reason);
    }

    @Test
    void returnsTheOriginalResultsWhenNoCandidateExists() {
        givenRuntime();
        givenMemoryCandidates(List.of());
        givenRaw(0.4d);
        when(ragRetrievalExecutionService.executeRewriteWithGeneration(any(), isNull()))
                .thenReturn(generated(new RetrievalExecutionDtos.RewriteExecutionResult(List.of(), false, 12L)));

        var response = service.execute(request("selective_rewrite", null, null));

        assertThat(response.finalQuery()).isEqualTo(QUERY);
        assertThat(response.retrievedChunkIds()).containsExactly("raw");
    }

    @ParameterizedTest
    @CsvSource({"legacy_python_score, false", "typo, false", "legacy_best_candidate, true"})
    void rejectsARuleThatThisEvaluationCannotUse(String rule, boolean official) {
        var runtime = explicitSnapshot().put("rewrite_rule", rule);
        when(chatRuntimeConfigService.getConfig(DOMAIN_ID)).thenReturn(config());

        assertEvalError(official ? officialRequest("selective_rewrite", runtime) : withRuntime(runtime),
                "unsupported_rewrite_rule", "rewrite_rule must be confidence_delta, or legacy_best_candidate "
                        + "to repeat a result without eval_policy_version");
        verifyNoInteractions(domainScopedRetrievalService, ragRetrievalExecutionService);
    }

    @Test
    void legacySelectiveEvalChoosesLowerCandidateIndexWithoutComparingRawConfidence() {
        givenRuntime();
        givenMemoryCandidates(List.of());
        var earlier = candidate(1, "earlier candidate", List.of(doc("chunk-earlier", 0.25d)), 0.25d);
        var later = candidate(2, "later candidate", List.of(doc("chunk-later", 0.25d)), 0.25d);
        when(ragRetrievalExecutionService.executeRewriteWithGeneration(any(), isNull()))
                .thenReturn(generated(new RetrievalExecutionDtos.RewriteExecutionResult(List.of(later, earlier), false, 12L)));

        var response = service.execute(withRuntime(legacyRule()));

        assertThat(response.finalQuery()).isEqualTo("earlier candidate");
        assertThat(response.retrievedChunkIds()).containsExactly("chunk-earlier");
        assertThat(response.rewriteRule())
                .isEqualTo(new RagRetrievalEvalDtos.RagRewriteRule("legacy_best_candidate", 1, null));
        verify(ragRetrievalExecutionService).executeRewriteWithGeneration(any(), isNull());
        verifyNoMoreInteractions(ragRetrievalExecutionService);
    }

    @Test
    void legacySelectiveEvalKeepsOriginalQueryWithAnEmptyResultWhenNoCandidateExists() {
        givenRuntime();
        givenMemoryCandidates(List.of());
        when(ragRetrievalExecutionService.executeRewriteWithGeneration(any(), isNull()))
                .thenReturn(generated(new RetrievalExecutionDtos.RewriteExecutionResult(List.of(), false, 12L)));

        var response = service.execute(withRuntime(legacyRule()));

        assertThat(response.finalQuery()).isEqualTo(QUERY);
        assertThat(response.retrievedChunkIds()).isEmpty();
        assertThat(response.warnings())
                .containsExactly("rewrite execution returned no candidates; retrievedChunkIds is empty");
        verify(ragRetrievalExecutionService).executeRewriteWithGeneration(any(), isNull());
        verifyNoMoreInteractions(ragRetrievalExecutionService);
    }

    @Test
    void anchorAwareRewriteCallsExecutionService() {
        givenRuntime();
        List<MemoryCandidate> memories = List.of(memory());
        List<RetrievalDoc> docs = List.of(doc("chunk-anchor", 0.95d));
        givenMemoryCandidates(memories);
        when(ragRetrievalExecutionService.executeRewriteWithGeneration(any(), isNull()))
                .thenReturn(generated(rewriteResult("anchored query", docs, true)));
        givenRaw(0.4d);

        RagRetrievalEvalDtos.RagRetrievalEvalResponse response = service.execute(request("anchor_aware_rewrite", null, null));

        ArgumentCaptor<RetrievalExecutionDtos.RewriteExecutionRequest> captor =
                ArgumentCaptor.forClass(RetrievalExecutionDtos.RewriteExecutionRequest.class);
        verify(ragRetrievalExecutionService).executeRewriteWithGeneration(captor.capture(), isNull());
        assertThat(captor.getValue().anchorInjectionEnabled()).isTrue();
        assertThat(captor.getValue().rawQuery()).isEqualTo(QUERY);
        assertThat(captor.getValue().memoryCandidates()).isEqualTo(memories);
        assertThat(captor.getValue().domainId()).isEqualTo(DOMAIN_ID);
        assertThat(response.selectedMode()).isEqualTo("anchor_aware_rewrite");
        assertThat(response.finalQuery()).isEqualTo("anchored query");
        assertThat(response.retrievedChunkIds()).containsExactly("chunk-anchor");
        verify(ragRetrievalExecutionService, never()).executeRawOnly(any());
        assertThat(response.persisted()).isFalse();
        assertThat(response.persistPolicy()).isEqualTo(RagPersistPolicy.NONE);
    }

    @Test
    void strategyRouterUsesCurrentJavaRouterRange() {
        givenRuntime();
        List<MemoryCandidate> memories = List.of(memory());
        givenMemoryCandidates(memories);
        when(queryStrategyRouter.route(any())).thenReturn(routeDecision(QueryStrategy.SYNTHETIC_SELECTIVE_REWRITE));
        when(ragRetrievalExecutionService.executeRewriteWithGeneration(any(), isNull()))
                .thenReturn(generated(rewriteResult("router rewrite", List.of(doc("chunk-router", 0.88d)), false)));
        givenRaw(0.4d);

        RagRetrievalEvalDtos.RagRetrievalEvalResponse response = service.execute(request(null, null, null));

        verify(queryStrategyRouter).route(any());
        verify(ragRetrievalExecutionService).executeRewriteWithGeneration(any(), isNull());
        assertThat(response.forcedMode()).isEqualTo("strategy_router");
        assertThat(response.selectedMode()).isEqualTo("selective_rewrite");
        assertThat(response.retrievedChunkIds()).containsExactly("chunk-router");
        assertThat(response.rewriteRule().name()).isEqualTo("confidence_delta");
    }

    @Test
    void strategyRouterSelectedAgenticRunsNoWriteAgenticEval() {
        givenRuntime();
        givenMemoryCandidates(List.of(memory()));
        when(queryStrategyRouter.route(any())).thenReturn(routeDecision(QueryStrategy.AGENTIC_MULTI_QUERY));
        when(agenticRetrievalService.execute(any(), isNull()))
                .thenReturn(agenticResult(List.of(doc("chunk-agentic-router", 0.89d))));

        RagRetrievalEvalDtos.RagRetrievalEvalResponse response = service.execute(request(null, null, null));

        ArgumentCaptor<AgenticExecutionDtos.AgenticExecutionRequest> captor =
                ArgumentCaptor.forClass(AgenticExecutionDtos.AgenticExecutionRequest.class);
        verify(agenticRetrievalService).execute(captor.capture(), isNull());
        assertThat(captor.getValue().persistPolicy()).isEqualTo(RagPersistPolicy.NONE);
        assertThat(captor.getValue().onlineQueryId()).isNull();
        assertThat(response.forcedMode()).isEqualTo("strategy_router");
        assertThat(response.selectedMode()).isEqualTo("agentic_multi_query");
        assertThat(response.retrievedChunkIds()).containsExactly("chunk-agentic-router");
        verify(ragRetrievalExecutionService, never()).executeRawOnly(any());
        verify(ragRetrievalExecutionService, never()).executeRewriteWithGeneration(any(), isNull());
    }

    @Test
    void forcedAgenticMultiQueryRunsNoWriteAgenticEval() {
        givenRuntime();
        givenMemoryCandidates(List.of(memory()));
        when(agenticRetrievalService.execute(any(), isNull()))
                .thenReturn(agenticResult(List.of(doc("chunk-agentic", 0.91d))));

        RagRetrievalEvalDtos.RagRetrievalEvalResponse response =
                service.execute(request("agentic_multi_query", null, null));

        ArgumentCaptor<AgenticExecutionDtos.AgenticExecutionRequest> captor =
                ArgumentCaptor.forClass(AgenticExecutionDtos.AgenticExecutionRequest.class);
        verify(agenticRetrievalService).execute(captor.capture(), isNull());
        assertThat(captor.getValue().persistPolicy()).isEqualTo(RagPersistPolicy.NONE);
        assertThat(captor.getValue().onlineQueryId()).isNull();
        assertThat(response.selectedMode()).isEqualTo("agentic_multi_query");
        assertThat(response.retrievedChunkIds()).containsExactly("chunk-agentic");
    }

    @Test
    void agenticUsesRecordedTopLevelLimitsAndRewriteModel() {
        givenRuntime();
        givenMemoryCandidates(List.of(memory()));
        var model = new RewriteModelSelection("gemini", "gemini-2.5-flash");
        when(runtimeOptionsService.resolveRewriteModel(eq(model.model()), isNull())).thenReturn(model);
        when(agenticRetrievalService.execute(any(), eq(model)))
                .thenReturn(agenticResult(List.of(doc("chunk-agentic", 0.91d))));
        var runtime = objectMapper.createObjectNode()
                .put("agentic_max_subqueries", 2)
                .put("agentic_rrf_k", 83)
                .put("llm_model", model.model());
        runtime.putObject("metadata").put("agenticMaxSubqueries", 4).put("agenticRrfK", 60);

        service.execute(new RagRetrievalEvalDtos.RagRetrievalEvalRequest(
                DOMAIN_ID, QUERY, "agentic_multi_query", null, null, null, true, true, false, runtime
        ));

        var captor = ArgumentCaptor.forClass(AgenticExecutionDtos.AgenticExecutionRequest.class);
        verify(agenticRetrievalService).execute(captor.capture(), eq(model));
        assertThat(captor.getValue().maxSubqueries()).isEqualTo(2);
        assertThat(captor.getValue().rrfK()).isEqualTo(83);
        assertThat(captor.getValue().persistPolicy()).isEqualTo(RagPersistPolicy.NONE);
    }

    @Test
    void rejectsOutOfCatalogRewriteModelBeforeProviderOrSearch() {
        when(chatRuntimeConfigService.getConfig(DOMAIN_ID)).thenReturn(config());
        when(chatReadinessService.evaluateReadiness(any())).thenReturn(readiness());
        String reason = "llm_model is not allowed by catalog: invalid-model";
        when(runtimeOptionsService.resolveRewriteModel(eq("invalid-model"), isNull()))
                .thenThrow(new IllegalArgumentException(reason));
        var runtime = explicitSnapshot().put("llm_rewrite_model", "invalid-model");

        assertEvalError(officialRequest("selective_rewrite", runtime), "invalid_eval_rewrite_model", reason);
        verify(domainScopedRetrievalService, never()).embeddingLiteral(any(), any());
        verifyNoInteractions(ragRetrievalExecutionService);
    }

    @Test
    void serviceDoesNotDependOnAskAnswerGenerationOrPersistenceWriteBeans() {
        List<Class<?>> fieldTypes = Arrays.stream(RagRetrievalEvalService.class.getDeclaredFields())
                .map(Field::getType)
                .toList();

        assertThat(fieldTypes)
                .doesNotContain(RagService.class, ChatAnswerService.class, ChunkRetrievalRepository.class, RagMemoryRepository.class, RagTraceRepository.class);
    }

    private void givenRuntime() {
        ChatConfigDtos.ChatRuntimeConfigResponse config = config();
        when(chatRuntimeConfigService.getConfig(DOMAIN_ID)).thenReturn(config);
        when(chatReadinessService.evaluateReadiness(config)).thenReturn(readiness());
        when(domainScopedRetrievalService.retrievalRuntime(any())).thenReturn(retrievalRuntime);
    }

    private void givenRaw(double confidence) {
        when(ragRetrievalExecutionService.executeRawRetrieval(any(), anyDouble()))
                .thenReturn(retrieval(QUERY, List.of(doc("raw", 0.8d)), confidence));
    }

    private ObjectNode legacyRule() {
        return objectMapper.createObjectNode().put("rewrite_rule", "legacy_best_candidate");
    }

    private RagRetrievalEvalDtos.RagRetrievalEvalRequest withRuntime(ObjectNode runtime) {
        return new RagRetrievalEvalDtos.RagRetrievalEvalRequest(
                DOMAIN_ID, QUERY, "selective_rewrite", 3, null, null, false, true, false, runtime
        );
    }

    private void givenMemoryCandidates(List<MemoryCandidate> memories) {
        when(domainScopedRetrievalService.embeddingLiteral(QUERY, retrievalRuntime)).thenReturn("embedding");
        when(domainScopedRetrievalService.findMemoryCandidates(
                eq(QUERY), eq("embedding"), anyInt(), anyString(),
                any(ChatConfigDtos.ChatRuntimeConfigResponse.class), eq(retrievalRuntime)
        )).thenCallRealMethod();
        when(domainScopedRetrievalService.findMemoryCandidates(
                eq(QUERY),
                eq("embedding"),
                anyInt(),
                anyString(),
                eq(DOMAIN_ID),
                anyList(),
                anyList(),
                anyList(),
                eq(retrievalRuntime)
        )).thenReturn(memories);
    }

    private RagRetrievalEvalDtos.RagRetrievalEvalRequest request(
            String forcedMode,
            RagPersistPolicy persistPolicy,
            Boolean answerGeneration
    ) {
        return request(forcedMode, persistPolicy, answerGeneration, false, true, false);
    }

    private RagRetrievalEvalDtos.RagRetrievalEvalRequest request(
            String forcedMode,
            RagPersistPolicy persistPolicy,
            Boolean answerGeneration,
            Boolean includeTrace,
            Boolean includeScores,
            Boolean includeMetadata
    ) {
        return new RagRetrievalEvalDtos.RagRetrievalEvalRequest(
                DOMAIN_ID,
                QUERY,
                forcedMode,
                3,
                persistPolicy,
                answerGeneration,
                includeTrace,
                includeScores,
                includeMetadata
        );
    }

    private ChatConfigDtos.ChatRuntimeConfigResponse config() {
        return new ChatConfigDtos.ChatRuntimeConfigResponse(
                DOMAIN_ID,
                "spring-security",
                "Spring Security",
                "en",
                true,
                "strategy_router",
                List.of("C"),
                "full_gating",
                UUID.fromString("22222222-2222-2222-2222-222222222222"),
                UUID.fromString("33333333-3333-3333-3333-333333333333"),
                List.of(UUID.fromString("22222222-2222-2222-2222-222222222222")),
                List.of(UUID.fromString("33333333-3333-3333-3333-333333333333")),
                "compact_anchor",
                true,
                false,
                "local",
                "intfloat/multilingual-e5-small",
                "dense_only",
                20,
                1.0d,
                0.0d,
                0.0d,
                10,
                5,
                5,
                2,
                0.35d,
                "fallback_raw",
                true,
                objectMapper.createObjectNode(),
                Instant.parse("2026-01-01T00:00:00Z"),
                true,
                "ready"
        );
    }

    private ChatReadinessDtos.ChatDomainReadinessResponse readiness() {
        return readiness(true);
    }

    private ChatReadinessDtos.ChatDomainReadinessResponse readiness(boolean promptActive) {
        return new ChatReadinessDtos.ChatDomainReadinessResponse(
                DOMAIN_ID,
                "spring-security",
                "Spring Security",
                "en",
                true,
                true,
                "strategy_router",
                true,
                List.of("C"),
                "full_gating",
                null,
                new ChatReadinessDtos.ChunkEmbeddingReadiness(
                        false, "intfloat/multilingual-e5-small", 1L, 1L, 0L, true, null),
                2L,
                2L,
                new ChatReadinessDtos.PromptBindingReadiness("rag_rewrite.ko", promptActive, null, null, null, null),
                null,
                true,
                List.of(),
                Instant.parse("2026-01-01T00:00:00Z")
        );
    }

    private RetrievalDoc doc(String chunkId, double score) {
        return doc(
                chunkId,
                score,
                "Spring Security FilterChainProxy documentation content that should be previewed"
        );
    }

    private RetrievalDoc doc(String chunkId, double score, String chunkText) {
        return new RetrievalDoc(
                "doc-1",
                chunkId,
                chunkText,
                score
        );
    }

    private MemoryCandidate memory() {
        return new MemoryCandidate(
                UUID.fromString("44444444-4444-4444-4444-444444444444"),
                "historical security filter query",
                "doc-1",
                objectMapper.createArrayNode().add("chunk-memory"),
                objectMapper.createArrayNode(),
                objectMapper.createObjectNode(),
                0.72d,
                "C",
                UUID.fromString("55555555-5555-5555-5555-555555555555"),
                DOMAIN_ID,
                "gated-query-1",
                "33333333-3333-3333-3333-333333333333",
                "22222222-2222-2222-2222-222222222222"
        );
    }

    private RetrievalExecutionDtos.RawOnlyExecutionResult rawResult(
            String query,
            List<RetrievalDoc> docs
    ) {
        return rawResult(query, query, docs);
    }

    private RetrievalExecutionDtos.RawOnlyExecutionResult rawResult(
            String query,
            String finalQuery,
            List<RetrievalDoc> docs
    ) {
        return new RetrievalExecutionDtos.RawOnlyExecutionResult(
                query,
                finalQuery,
                retrieval(query, docs, 0.9d),
                11L
        );
    }

    private RetrievalExecutionDtos.RewriteExecutionResult rewriteResult(
            String finalQuery,
            List<RetrievalDoc> docs,
            boolean anchorInjectionEnabled
    ) {
        return new RetrievalExecutionDtos.RewriteExecutionResult(
                List.of(candidate(finalQuery, docs, 0.85d)),
                anchorInjectionEnabled,
                12L
        );
    }

    private RetrievalExecutionDtos.ExecutedRewriteCandidate candidate(
            String query,
            List<RetrievalDoc> docs,
            double confidence
    ) {
        return candidate(1, query, docs, confidence);
    }

    private RetrievalExecutionDtos.ExecutedRewriteCandidate candidate(
            int index,
            String query,
            List<RetrievalDoc> docs,
            double confidence
    ) {
        return new RetrievalExecutionDtos.ExecutedRewriteCandidate(
                index,
                "candidate-" + index,
                query,
                objectMapper.createObjectNode(),
                retrieval(query, docs, confidence)
        );
    }

    private RetrievalExecutionDtos.RetrievalMaterial retrieval(
            String query,
            List<RetrievalDoc> docs,
            double confidence
    ) {
        return new RetrievalExecutionDtos.RetrievalMaterial(
                query,
                docs,
                docs,
                confidence,
                "retriever",
                "reranker",
                objectMapper.createObjectNode(),
                10L
        );
    }

    private QueryRouteDecision routeDecision(QueryStrategy strategy) {
        return new QueryRouteDecision(
                strategy,
                "test",
                true,
                false,
                false,
                null,
                "strategy_router",
                "compact_anchor",
                true,
                Map.of()
        );
    }

    private AgenticExecutionDtos.AgenticExecutionResult agenticResult(List<RetrievalDoc> docs) {
        AgenticPlanningDtos.AgenticQueryPlan plan = new AgenticPlanningDtos.AgenticQueryPlan(
                QUERY,
                DOMAIN_ID,
                "spring-security",
                "Spring Security",
                4,
                List.of(new AgenticPlanningDtos.AgenticSubquery(
                        1,
                        QUERY,
                        "original_query",
                        1.0d,
                        objectMapper.createObjectNode()
                )),
                "fallback-original-query",
                true,
                "test",
                objectMapper.createObjectNode()
        );
        return new AgenticExecutionDtos.AgenticExecutionResult(
                plan,
                List.of(),
                List.of(),
                docs,
                false,
                "agentic_multi_query_rrf",
                null,
                1L,
                14L,
                objectMapper.createObjectNode()
        );
    }

    private void assertEvalError(
            RagRetrievalEvalDtos.RagRetrievalEvalRequest request,
            String code,
            String message
    ) {
        assertThatThrownBy(() -> service.execute(request))
                .isInstanceOf(RagRetrievalEvalException.class)
                .hasMessage(message)
                .satisfies(exception ->
                        assertThat(((RagRetrievalEvalException) exception).code()).isEqualTo(code));
    }
}
