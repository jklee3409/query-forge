package io.queryforge.backend.rag.chat.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.queryforge.backend.rag.chat.dto.ChatDtos;
import io.queryforge.backend.rag.chat.service.ChatRequestPreparer.PreparedChat;
import io.queryforge.backend.rag.chat.service.ChatResponseAssembler.AgenticSettings;
import io.queryforge.backend.rag.chat.service.ChatResponseAssembler.AnswerDraft;
import io.queryforge.backend.rag.chat.service.ChatRouting.ChatRoute;
import io.queryforge.backend.rag.retrieval.agentic.dto.AgenticExecutionDtos;
import io.queryforge.backend.rag.retrieval.agentic.dto.AgenticExecutionDtos.AgenticExecutionRequest;
import io.queryforge.backend.rag.retrieval.agentic.dto.AgenticRetrievalDtos;
import io.queryforge.backend.rag.retrieval.agentic.service.AgenticRetrievalService;
import io.queryforge.backend.rag.retrieval.candidate.model.RetrievalDoc;
import io.queryforge.backend.rag.retrieval.execution.model.RagPersistPolicy;
import io.queryforge.backend.rag.retrieval.memory.model.MemoryCandidate;
import io.queryforge.backend.rag.retrieval.routing.dto.QueryRouteDecision;
import io.queryforge.backend.rag.runtime.configuration.dto.ChatConfigDtos;
import io.queryforge.backend.rag.trace.write.agentic.dto.AgenticTraceWriteDtos;
import io.queryforge.backend.rag.trace.write.agentic.service.AgenticTracePersistenceService;
import io.queryforge.backend.rag.trace.write.dto.TraceWriteResults;
import io.queryforge.backend.rag.trace.write.repository.RagTraceRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.queryforge.backend.rag.retrieval.rewrite.service.RewriteScoring.confidence;

@Service
@RequiredArgsConstructor
class AgenticChatService {

    private final ChatResponseAssembler responses;
    private final RagTraceRepository traceRepository;
    private final AgenticTracePersistenceService agenticTracePersistenceService;
    private final AgenticRetrievalService agenticRetrievalService;
    private final ObjectMapper objectMapper;

    ChatDtos.AskResponse askAgentic(
            UUID onlineQueryId, PreparedChat chat, ChatRoute route, List<MemoryCandidate> memories, ChatTimings timings
    ) {
        String rawQuery = chat.rawQuery();
        ChatConfigDtos.ChatRuntimeConfigResponse config = chat.config();
        String mode = chat.mode();
        QueryRouteDecision routeDecision = route.decision();
        int retrievalTopK = chat.settings().retrievalTopK();
        AgenticSettings agenticSettings = responses.agenticSettings(config.metadata());
        AgenticExecutionRequest request = new AgenticExecutionRequest(
                rawQuery,
                onlineQueryId,
                config,
                chat.readiness(),
                chat.sessionContext(),
                memories,
                mode,
                chat.rewriteQueryProfile(),
                chat.memoryPreset(),
                chat.settings(),
                agenticSettings.maxSubqueries(),
                agenticSettings.rrfK(),
                retrievalTopK,
                RagPersistPolicy.ONLINE_QUERY
        );
        JsonNode memoryTopNJson = objectMapper.valueToTree(memories);
        long stageStart = System.nanoTime();
        AgenticExecutionDtos.AgenticExecutionResult agenticResult = agenticRetrievalService.execute(request);
        timings.set("agenticPlanningMs", agenticResult.planningLatencyMs());
        timings.record("agenticRetrievalMs", stageStart);

        stageStart = System.nanoTime();
        List<RetrievalDoc> mergedDocs = agenticResult.mergedDocs();
        agenticTracePersistenceService.persistAgenticFinalRerankTrace(
                new AgenticTraceWriteDtos.AgenticFinalRerankTracePersistenceRequest(
                        RagPersistPolicy.ONLINE_QUERY,
                        onlineQueryId,
                        AgenticTraceWriteDtos.AgenticRetrievalExecutionKind.AGENTIC_MULTI_QUERY,
                        mergedDocs,
                        "agentic-rrf",
                        "agentic-rrf",
                        0L
                )
        );
        timings.record("rerankMs", stageStart);

        stageStart = System.nanoTime();
        AnswerDraft answerDraft = responses.buildAnswer(
                rawQuery,
                rawQuery,
                config.displayName(),
                mergedDocs
        );
        ObjectNode answerMetadata = objectMapper.createObjectNode();
        answerMetadata.put("source", "llm-chat-answer");
        answerMetadata.put("agentic_multi_query", true);
        traceRepository.insertAnswer(
                onlineQueryId,
                answerDraft.answerText(),
                objectMapper.valueToTree(answerDraft.citedDocumentIds()),
                objectMapper.valueToTree(answerDraft.citedChunkIds()),
                answerDraft.modelName(),
                answerMetadata
        );
        timings.record("answerGenerationMs", stageStart);

        Map<String, Long> latencyBreakdown = timings.finish();

        double denseHint = memories.isEmpty() ? 0.0d : memories.getFirst().similarity();
        double selectedConfidence = confidence(mergedDocs, denseHint);
        JsonNode latencyBreakdownJson = objectMapper.valueToTree(latencyBreakdown);
        agenticTracePersistenceService.persistAgenticOnlineQueryDecision(
                new AgenticTraceWriteDtos.AgenticOnlineQueryDecisionPersistenceRequest(
                        RagPersistPolicy.ONLINE_QUERY,
                        onlineQueryId,
                        AgenticTraceWriteDtos.AgenticRetrievalExecutionKind.AGENTIC_MULTI_QUERY,
                        rawQuery,
                        rawQuery,
                        agenticResult.rewriteApplied(),
                        memoryTopNJson,
                        selectedConfidence,
                        null,
                        mergedDocs.size(),
                        agenticResult.selectedReason(),
                        agenticResult.rejectedReason(),
                        latencyBreakdownJson
                )
        );
        ObjectNode agenticEnvelope = responses.agenticMetadataEnvelope(agenticResult, agenticSettings, retrievalTopK, routeDecision);
        agenticTracePersistenceService.mergeAgenticOnlineQueryMetadata(
                new AgenticTraceWriteDtos.AgenticOnlineQueryMetadataMergePersistenceRequest(
                        RagPersistPolicy.ONLINE_QUERY,
                        onlineQueryId,
                        AgenticTraceWriteDtos.AgenticRetrievalExecutionKind.AGENTIC_MULTI_QUERY,
                        agenticEnvelope,
                        "agentic_retrieval"
                )
        );

        boolean gatingApplied = !"raw_only".equals(mode) && !"memory_only_ungated".equals(mode);
        boolean selectiveRewrite = mode.startsWith("selective_rewrite");
        ObjectNode rewriteMetadata = responses.rewriteLogMetadata(
                config,
                chat.rewriteQueryProfile(),
                chat.settings(),
                latencyBreakdown,
                chat.retrievalRuntime(),
                routeDecision
        );
        rewriteMetadata.set("agentic_retrieval", agenticEnvelope);
        TraceWriteResults.OnlineRewriteLogPersistenceResult rewriteLogPersistence =
                agenticTracePersistenceService.createAgenticOnlineRewriteLogTrace(
                        new AgenticTraceWriteDtos.AgenticOnlineRewriteLogPersistenceRequest(
                                RagPersistPolicy.ONLINE_QUERY,
                                onlineQueryId,
                                null,
                                AgenticTraceWriteDtos.AgenticRetrievalExecutionKind.AGENTIC_MULTI_QUERY,
                                rawQuery,
                                rawQuery,
                                mode,
                                responses.generationMethodCodes(memories),
                                responses.generationBatchIds(memories),
                                gatingApplied,
                                chat.gatingPreset(),
                                agenticResult.rewriteApplied(),
                                selectiveRewrite,
                                chat.useSessionContext(),
                                selectedConfidence,
                                selectedConfidence,
                                0.0d,
                                agenticResult.selectedReason(),
                                agenticResult.rejectedReason(),
                                rewriteMetadata
                        )
                );
        UUID rewriteLogId = rewriteLogPersistence.rewriteLogId();

        for (int index = 0; index < memories.size(); index++) {
            MemoryCandidate memoryCandidate = memories.get(index);
            agenticTracePersistenceService.insertAgenticMemoryRetrievalTrace(
                    new AgenticTraceWriteDtos.AgenticMemoryRetrievalLogPersistenceRequest(
                            RagPersistPolicy.ONLINE_QUERY,
                            onlineQueryId,
                            rewriteLogId,
                            AgenticTraceWriteDtos.AgenticRetrievalExecutionKind.AGENTIC_MULTI_QUERY,
                            index + 1,
                            memoryCandidate,
                            objectMapper.valueToTree(Map.of(
                                    "gating_preset", chat.gatingPreset(),
                                    "generation_batch_id", memoryCandidate.generationBatchId() == null ? "" : memoryCandidate.generationBatchId().toString(),
                                    "source_gate_run_id", memoryCandidate.sourceGateRunId() == null ? "" : memoryCandidate.sourceGateRunId(),
                                    "source_gating_batch_id", memoryCandidate.sourceGatingBatchId() == null ? "" : memoryCandidate.sourceGatingBatchId(),
                                    "agentic_role", "planner_memory_hint"
                            ))
                    )
            );
        }

        List<AgenticExecutionDtos.PersistedRewriteCandidate> persistedCandidates = agenticResult.persistedCandidates();
        for (int index = 0; index < persistedCandidates.size(); index++) {
            AgenticExecutionDtos.PersistedRewriteCandidate candidate = persistedCandidates.get(index);
            ObjectNode candidateMetadata = objectMapper.createObjectNode();
            candidateMetadata.put("mode", mode);
            candidateMetadata.put("selected_reason", agenticResult.selectedReason());
            candidateMetadata.put("agentic_multi_query", true);
            agenticTracePersistenceService.insertAgenticRewriteCandidateTrace(
                    new AgenticTraceWriteDtos.AgenticRewriteCandidateLogPersistenceRequest(
                            RagPersistPolicy.ONLINE_QUERY,
                            onlineQueryId,
                            rewriteLogId,
                            candidate.rewriteCandidateId(),
                            AgenticTraceWriteDtos.AgenticRetrievalExecutionKind.AGENTIC_MULTI_QUERY,
                            index + 1,
                            candidate.label(),
                            candidate.query(),
                            candidate.confidence(),
                            candidate.selected(),
                            candidate.selected() ? null : candidate.rejectedReason(),
                            objectMapper.valueToTree(candidate.retrieved()),
                            candidate.scoreBreakdown(),
                            candidateMetadata
                    )
            );
        }

        AgenticRetrievalDtos.AgenticRetrievalMetadata responseMetadata = responses.toAgenticMetadata(agenticResult, agenticSettings, retrievalTopK);
        return new ChatDtos.AskResponse(
                onlineQueryId,
                answerDraft.answerText(),
                rawQuery,
                rawQuery,
                agenticResult.rewriteApplied(),
                responses.toAgenticRewriteDtos(persistedCandidates),
                responses.toScoredDocs(mergedDocs),
                responses.toScoredDocs(mergedDocs),
                memoryTopNJson,
                answerDraft.modelName(),
                answerDraft.citedDocumentIds(),
                answerDraft.citedChunkIds(),
                config,
                latencyBreakdown,
                responseMetadata
        );
    }
}
