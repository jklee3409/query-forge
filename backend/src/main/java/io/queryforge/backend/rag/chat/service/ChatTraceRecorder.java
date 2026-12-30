package io.queryforge.backend.rag.chat.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.queryforge.backend.rag.chat.service.ChatRequestPreparer.PreparedChat;
import io.queryforge.backend.rag.chat.service.ChatResponseAssembler.AgenticSettings;
import io.queryforge.backend.rag.chat.service.ChatResponseAssembler.AnswerDraft;
import io.queryforge.backend.rag.chat.service.ChatRewriteFlow.RewriteOutcome;
import io.queryforge.backend.rag.chat.service.ChatRouting.ChatRoute;
import io.queryforge.backend.rag.retrieval.candidate.model.RetrievalDoc;
import io.queryforge.backend.rag.retrieval.execution.dto.RetrievalExecutionDtos.ExecutedRewriteCandidate;
import io.queryforge.backend.rag.retrieval.execution.dto.RetrievalExecutionDtos.NonAgenticExecutionKind;
import io.queryforge.backend.rag.retrieval.execution.dto.RetrievalExecutionDtos.RetrievalMaterial;
import io.queryforge.backend.rag.retrieval.execution.model.RagPersistPolicy;
import io.queryforge.backend.rag.retrieval.memory.model.MemoryCandidate;
import io.queryforge.backend.rag.retrieval.rewrite.policy.RewriteDecisionPolicy.Decision;
import io.queryforge.backend.rag.trace.write.dto.RagTraceWriteDtos;
import io.queryforge.backend.rag.trace.write.dto.RagTraceWriteDtos.RawOnlyTraceWriteScope;
import io.queryforge.backend.rag.trace.write.dto.RagTraceWriteDtos.RewriteCandidateTraceWriteScope;
import io.queryforge.backend.rag.trace.write.repository.RagTraceRepository;
import io.queryforge.backend.rag.trace.write.service.RagTracePersistenceService;
import lombok.RequiredArgsConstructor;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.queryforge.backend.rag.retrieval.rewrite.service.RewriteScoring.confidence;
import static io.queryforge.backend.rag.retrieval.rewrite.service.RewriteScoring.scoreBreakdown;

/** Stores each step of a non-agentic chat as it finishes. Every write commits on its own, so a failed chat keeps the earlier rows. */
@Component
@RequiredArgsConstructor
class ChatTraceRecorder {

    private final ChatResponseAssembler responses;
    private final RagTraceRepository traceRepository;
    private final RagTracePersistenceService ragTracePersistenceService;
    private final ObjectMapper objectMapper;

    UUID start(PreparedChat chat, ChatRoute route) {
        ObjectNode metadata = responses.runtimeMetadata(chat.config());
        metadata.set("router", responses.routerMetadata(route.decision()));
        AgenticSettings agenticSettings = responses.agenticSettings(chat.config().metadata());
        if (agenticSettings.enabled()) {
            metadata.set("agentic_retrieval",
                    responses.agenticSettingsMetadata(agenticSettings, chat.settings().retrievalTopK()));
        }
        // Leads from the stored question to its log lines.
        metadata.put("trace_id", MDC.get("traceId"));
        return traceRepository.createOnlineQuery(
                chat.config().domainId(),
                chat.sessionId(),
                chat.rawQuery(),
                chat.sessionContext(),
                chat.mode(),
                chat.settings().rewriteThreshold(),
                metadata
        );
    }

    /** Only the type is stored. The message can hold details of the server and is in the log under the trace ID. */
    void failed(UUID onlineQueryId, RuntimeException failure) {
        try {
            traceRepository.mergeOnlineQueryMetadata(onlineQueryId,
                    objectMapper.createObjectNode().put("failure_type", failure.getClass().getSimpleName()));
        } catch (RuntimeException exception) {
            failure.addSuppressed(exception);
        }
    }

    void rawRetrieval(UUID onlineQueryId, PreparedChat chat, ChatRoute route, RetrievalMaterial raw) {
        if (rawOnlyRun(chat, route)) {
            persistRawOnlyTrace(onlineQueryId, chat, raw, chat.rawQuery(), raw.rerankedDocs(), null,
                    RawOnlyTraceWriteScope.RETRIEVAL);
            return;
        }
        traceRepository.insertRetrievalResults(
                onlineQueryId,
                null,
                "raw",
                raw.retrievedDocs(),
                chat.mode(),
                raw.retrieverName(),
                raw.retrievalMetadata()
        );
    }

    UUID candidate(
            UUID onlineQueryId, PreparedChat chat, ChatRoute route, List<MemoryCandidate> memories,
            ExecutedRewriteCandidate candidate
    ) {
        UUID candidateId = ragTracePersistenceService.createRewriteCandidateTrace(
                new RagTraceWriteDtos.CreateRewriteCandidateTracePersistenceRequest(
                        RagPersistPolicy.ONLINE_QUERY,
                        onlineQueryId,
                        route.rewriteKind(),
                        candidate.index(),
                        candidate.label(),
                        candidate.query(),
                        candidate.metadata(),
                        responses.memorySourceIds(memories),
                        objectMapper.valueToTree(candidate.rerankedDocs()),
                        candidate.confidence(),
                        scoreBreakdown(objectMapper, candidate.rerankedDocs(), memories)
                )
        ).rewriteCandidateId();
        ragTracePersistenceService.persistRewriteCandidateTrace(
                new RagTraceWriteDtos.RewriteCandidateTracePersistenceRequest(
                        RagPersistPolicy.ONLINE_QUERY,
                        onlineQueryId,
                        candidateId,
                        route.rewriteKind(),
                        candidate.index(),
                        candidate.query(),
                        candidate.label(),
                        chat.mode(),
                        candidate.localRetrievedDocs(),
                        candidate.rerankedDocs(),
                        candidate.retrievalMetadata(),
                        candidate.retrieverName(),
                        candidate.rerankerModel(),
                        candidate.latencyMs(),
                        RewriteCandidateTraceWriteScope.CANDIDATE_RETRIEVAL
                )
        );
        return candidateId;
    }

    void adoption(UUID onlineQueryId, ChatRoute route, UUID candidateId, boolean adopted, String rejectedReason) {
        ragTracePersistenceService.markRewriteCandidateAdopted(
                new RagTraceWriteDtos.RewriteCandidateAdoptionPersistenceRequest(
                        RagPersistPolicy.ONLINE_QUERY,
                        onlineQueryId,
                        candidateId,
                        route.rewriteKind(),
                        adopted,
                        rejectedReason
                )
        );
    }

    void finalDocs(
            UUID onlineQueryId, PreparedChat chat, ChatRoute route, RetrievalMaterial raw, RewriteOutcome outcome
    ) {
        Decision decision = outcome.decision();
        ExecutedRewriteCandidate selected = decision.selectedCandidate();
        if (rawOnlyRun(chat, route)) {
            persistRawOnlyTrace(onlineQueryId, chat, raw, decision.finalQuery(), decision.finalRetrieved(),
                    raw.rerankerModel(), RawOnlyTraceWriteScope.RERANK);
        } else if (selected != null) {
            ragTracePersistenceService.persistRewriteCandidateTrace(
                    new RagTraceWriteDtos.RewriteCandidateTracePersistenceRequest(
                            RagPersistPolicy.ONLINE_QUERY,
                            onlineQueryId,
                            outcome.selectedId(),
                            route.rewriteKind(),
                            selected.index(),
                            selected.query(),
                            selected.label(),
                            chat.mode(),
                            List.of(),
                            decision.finalRetrieved(),
                            objectMapper.createObjectNode(),
                            null,
                            raw.rerankerModel(),
                            0L,
                            RewriteCandidateTraceWriteScope.CANDIDATE_RERANK
                    )
            );
        } else {
            traceRepository.insertRerankResults(onlineQueryId, null, decision.finalRetrieved(), raw.rerankerModel());
        }
    }

    void answer(UUID onlineQueryId, AnswerDraft answer) {
        traceRepository.insertAnswer(
                onlineQueryId,
                answer.answerText(),
                objectMapper.valueToTree(answer.citedDocumentIds()),
                objectMapper.valueToTree(answer.citedChunkIds()),
                answer.modelName(),
                objectMapper.createObjectNode().put("source", "llm-chat-answer")
        );
    }

    void complete(
            UUID onlineQueryId, PreparedChat chat, ChatRoute route, List<MemoryCandidate> memories, RetrievalMaterial raw,
            RewriteOutcome outcome, Map<String, Long> latencyBreakdown
    ) {
        Decision decision = outcome.decision();
        ExecutedRewriteCandidate selected = decision.selectedCandidate();
        NonAgenticExecutionKind kind = route.rawOnly() || chat.rawOnlyMode()
                ? NonAgenticExecutionKind.RAW_ONLY : route.rewriteKind();
        ragTracePersistenceService.persistOnlineQueryDecision(
                new RagTraceWriteDtos.OnlineQueryDecisionPersistenceRequest(
                        RagPersistPolicy.ONLINE_QUERY,
                        onlineQueryId,
                        kind,
                        chat.rawQuery(),
                        decision.finalQuery(),
                        decision.rewriteApplied(),
                        objectMapper.valueToTree(memories),
                        raw.confidence(),
                        outcome.selectedId(),
                        decision.finalRetrieved().size(),
                        decision.selectedReason(),
                        decision.rejectedReason(),
                        objectMapper.valueToTree(latencyBreakdown)
                )
        );
        ragTracePersistenceService.mergeOnlineQueryMetadata(
                new RagTraceWriteDtos.OnlineQueryMetadataMergePersistenceRequest(
                        RagPersistPolicy.ONLINE_QUERY,
                        onlineQueryId,
                        kind,
                        responses.routerMetadataEnvelope(route.decision()),
                        "router"
                )
        );
        double selectedConfidence = confidence(decision.finalRetrieved(), memories.isEmpty() ? 0.0d : memories.getFirst().similarity());
        ragTracePersistenceService.persistOnlineRewriteLogs(
                new RagTraceWriteDtos.OnlineRewriteLogPersistenceRequest(
                        RagPersistPolicy.ONLINE_QUERY,
                        onlineQueryId,
                        null,
                        kind,
                        chat.rawQuery(),
                        decision.finalQuery(),
                        chat.mode(),
                        responses.generationMethodCodes(memories),
                        responses.generationBatchIds(memories),
                        !chat.rawOnlyMode() && !"memory_only_ungated".equals(chat.mode()),
                        chat.gatingPreset(),
                        decision.rewriteApplied(),
                        chat.mode().startsWith("selective_rewrite"),
                        chat.useSessionContext(),
                        raw.confidence(),
                        selectedConfidence,
                        selectedConfidence - raw.confidence(),
                        decision.selectedReason(),
                        decision.rejectedReason(),
                        responses.rewriteLogMetadata(chat.config(), chat.rewriteQueryProfile(), chat.settings(),
                                latencyBreakdown, chat.retrievalRuntime(), route.decision())
                ),
                memories,
                outcome.candidates().executed(),
                outcome.candidates().storedIds(),
                selected == null ? null : selected.index()
        );
    }

    private boolean rawOnlyRun(PreparedChat chat, ChatRoute route) {
        return chat.rawOnlyMode() && route.rawOnly();
    }

    private void persistRawOnlyTrace(
            UUID onlineQueryId, PreparedChat chat, RetrievalMaterial raw, String finalQuery,
            List<RetrievalDoc> rerankedDocs, String rerankerModel, RawOnlyTraceWriteScope scope
    ) {
        ragTracePersistenceService.persistRawOnlyTrace(new RagTraceWriteDtos.RawOnlyTracePersistenceRequest(
                RagPersistPolicy.ONLINE_QUERY,
                onlineQueryId,
                chat.rawQuery(),
                finalQuery,
                chat.mode(),
                raw.retrievedDocs(),
                rerankedDocs,
                raw.retrievalMetadata(),
                raw.retrieverName(),
                rerankerModel,
                raw.latencyMs(),
                scope
        ));
    }
}
