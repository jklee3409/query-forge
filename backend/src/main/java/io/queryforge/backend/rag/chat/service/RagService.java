package io.queryforge.backend.rag.chat.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.queryforge.backend.rag.chat.dto.ChatDtos;
import io.queryforge.backend.rag.chat.service.ChatResponseAssembler.AgenticSettings;
import io.queryforge.backend.rag.chat.service.ChatResponseAssembler.AnswerDraft;
import io.queryforge.backend.rag.chat.service.ChatRequestPreparer.PreparedChat;
import io.queryforge.backend.rag.chat.service.ChatRouting.ChatRoute;
import io.queryforge.backend.rag.retrieval.agentic.dto.AgenticExecutionDtos.AgenticExecutionRequest;
import io.queryforge.backend.rag.retrieval.candidate.dto.RetrievalDtos;
import io.queryforge.backend.rag.retrieval.candidate.model.RetrievalDoc;
import io.queryforge.backend.rag.retrieval.candidate.service.DomainScopedRetrievalService;
import io.queryforge.backend.rag.retrieval.execution.dto.RetrievalExecutionDtos.ExecutedRewriteCandidate;
import io.queryforge.backend.rag.retrieval.execution.dto.RetrievalExecutionDtos.RawRetrievalRequest;
import io.queryforge.backend.rag.retrieval.execution.dto.RetrievalExecutionDtos.RetrievalMaterial;
import io.queryforge.backend.rag.retrieval.execution.dto.RetrievalExecutionDtos.RewriteExecutionRequest;
import io.queryforge.backend.rag.retrieval.execution.dto.RetrievalExecutionDtos.RewriteExecutionResult;
import io.queryforge.backend.rag.retrieval.execution.model.RagPersistPolicy;
import io.queryforge.backend.rag.retrieval.execution.service.RagRetrievalExecutionService;
import io.queryforge.backend.rag.retrieval.memory.model.MemoryCandidate;
import io.queryforge.backend.rag.retrieval.rewrite.dto.RewriteDtos;
import io.queryforge.backend.rag.retrieval.rewrite.policy.RewriteDecisionPolicy;
import io.queryforge.backend.rag.retrieval.rewrite.policy.RewriteDecisionPolicy.Decision;
import io.queryforge.backend.rag.retrieval.rewrite.service.RewriteDomainContext;
import io.queryforge.backend.rag.retrieval.routing.dto.QueryRouteDecision;
import io.queryforge.backend.rag.runtime.configuration.dto.ChatConfigDtos;
import io.queryforge.backend.rag.runtime.configuration.model.RagExecutionSettings;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.queryforge.backend.rag.retrieval.rewrite.service.RewriteScoring.confidence;
import static io.queryforge.backend.rag.retrieval.rewrite.service.RewriteScoring.scoreBreakdown;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class RagService {

    private final ChatRequestPreparer requestPreparer;
    private final ChatRouting routing;
    private final ChatTraceRecorder traces;
    private final ChatResponseAssembler responses;
    private final AgenticChatService agenticChatService;
    private final DomainScopedRetrievalService domainScopedRetrievalService;
    private final RagRetrievalExecutionService ragRetrievalExecutionService;
    private final ObjectMapper objectMapper;

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ChatDtos.AskResponse ask(ChatDtos.AskRequest request) {
        PreparedChat chat = requestPreparer.prepare(request);
        ChatRoute route = routing.start(chat);
        String rawQuery = chat.rawQuery();
        ChatConfigDtos.ChatRuntimeConfigResponse config = chat.config();
        String mode = chat.mode();
        RagExecutionSettings settings = chat.settings();
        int retrievalTopK = settings.retrievalTopK();
        int rerankTopN = settings.rerankTopN();
        double threshold = settings.rewriteThreshold();
        RetrievalDtos.RetrievalRuntime retrievalRuntime = chat.retrievalRuntime();
        AgenticSettings configuredAgenticSettings = responses.agenticSettings(config.metadata());

        Instant started = Instant.now();
        long stageStart = System.nanoTime();
        UUID onlineQueryId = traces.start(chat, route);
        long createQueryLatency = responses.elapsedMs(stageStart);

        stageStart = System.nanoTime();
        String rawEmbeddingLiteral = domainScopedRetrievalService.embeddingLiteral(rawQuery, retrievalRuntime);
        List<MemoryCandidate> memoryCandidates;
        if (route.rawOnly()) {
            memoryCandidates = List.of();
        } else {
            memoryCandidates = domainScopedRetrievalService.findMemoryCandidates(
                    rawQuery,
                    rawEmbeddingLiteral,
                    settings.memoryTopN(),
                    chat.memoryPreset(),
                    config,
                    retrievalRuntime
            );
        }
        long memoryLatency = responses.elapsedMs(stageStart);
        boolean memoryAvailable = !memoryCandidates.isEmpty();

        if (route.agentic()) {
            route = routing.refine(route, memoryAvailable);
        }
        if ("agentic_multi_query".equals(mode) || route.agentic()) {
            AgenticSettings agenticSettings = new AgenticSettings(
                    true,
                    configuredAgenticSettings.maxSubqueries(),
                    configuredAgenticSettings.mergeStrategy(),
                    configuredAgenticSettings.rrfK()
            );
            AgenticExecutionRequest agenticRequest = new AgenticExecutionRequest(
                    rawQuery,
                    onlineQueryId,
                    config,
                    chat.readiness(),
                    chat.sessionContext(),
                    memoryCandidates,
                    mode,
                    chat.rewriteQueryProfile(),
                    chat.memoryPreset(),
                    settings,
                    agenticSettings.maxSubqueries(),
                    agenticSettings.rrfK(),
                    retrievalTopK,
                    RagPersistPolicy.ONLINE_QUERY
            );
            return agenticChatService.askAgentic(
                    agenticRequest,
                    route.decision(),
                    chat.gatingPreset(),
                    chat.useSessionContext(),
                    retrievalRuntime,
                    createQueryLatency,
                    memoryLatency,
                    started,
                    agenticSettings
            );
        }

        JsonNode memoryTopNJson = objectMapper.valueToTree(memoryCandidates);
        double rawDense = memoryAvailable ? memoryCandidates.getFirst().similarity() : 0.0d;
        RetrievalMaterial rawRetrieval = ragRetrievalExecutionService.executeRawRetrieval(
                new RawRetrievalRequest(rawQuery, rawEmbeddingLiteral, retrievalTopK, rerankTopN,
                        config.domainId(), retrievalRuntime),
                rawDense
        );
        double rawConfidence = rawRetrieval.confidence();
        long rawRetrievalLatency = rawRetrieval.latencyMs();
        traces.rawRetrieval(onlineQueryId, chat, route, rawRetrieval);

        if (route.decision().routerEnabled() && !route.rawOnly()) {
            route = routing.refine(route, memoryAvailable).withRawConfidence(rawConfidence);
        }
        QueryRouteDecision routeDecision = route.decision();
        boolean rawOnlyRoute = route.rawOnly();

        stageStart = System.nanoTime();
        List<ExecutedRewriteCandidate> scoredCandidates = new ArrayList<>();
        Map<Integer, UUID> candidateIds = new HashMap<>();
        if (!rawOnlyRoute) {
            boolean selectiveExecution = route.selectiveRewrite(mode);
            boolean anchorAwareExecution = !selectiveExecution && route.anchorAware();
            RewriteExecutionRequest executionRequest = new RewriteExecutionRequest(
                    rawQuery,
                    chat.sessionContext(),
                    memoryCandidates,
                    settings.rewriteCandidateCount(),
                    routeDecision.rewriteQueryProfile(),
                    RewriteDomainContext.create(objectMapper, config),
                    retrievalTopK,
                    rerankTopN,
                    config.domainId(),
                    retrievalRuntime,
                    rawDense,
                    anchorAwareExecution
            );
            if (selectiveExecution || anchorAwareExecution) {
                RewriteExecutionResult execution = ragRetrievalExecutionService.executeRewrite(executionRequest);
                scoredCandidates.addAll(execution.candidates());
                for (ExecutedRewriteCandidate candidate : scoredCandidates) {
                    UUID candidateId = traces.candidate(onlineQueryId, chat, route, memoryCandidates, candidate);
                    candidateIds.put(candidate.index(), candidateId);
                }
            } else {
                // This path records each completed candidate before executing the next.
                List<RewriteDtos.CandidateTemplate> templates =
                        ragRetrievalExecutionService.generateRewriteCandidates(executionRequest);
                for (int index = 0; index < templates.size(); index++) {
                    ExecutedRewriteCandidate candidate = ragRetrievalExecutionService.executeCandidate(
                            executionRequest, index + 1, templates.get(index)
                    );
                    UUID candidateId = traces.candidate(onlineQueryId, chat, route, memoryCandidates, candidate);
                    candidateIds.put(candidate.index(), candidateId);
                    scoredCandidates.add(candidate);
                }
            }
        }
        long candidateLatency = responses.elapsedMs(stageStart);

        stageStart = System.nanoTime();
        RetrievalMaterial memoryRetrieval = null;
        if (!rawOnlyRoute && memoryAvailable && RewriteDecisionPolicy.usesMemoryQuery(mode)) {
            memoryRetrieval = ragRetrievalExecutionService.executeMemoryRetrieval(
                    memoryCandidates.getFirst(), rawRetrieval.rerankedDocs().size(), config.domainId(), retrievalRuntime
            );
        }
        Decision decision = rawOnlyRoute
                ? RewriteDecisionPolicy.routerRawOnly(rawRetrieval, routeDecision)
                : RewriteDecisionPolicy.decide(mode, rawRetrieval, scoredCandidates, threshold, memoryRetrieval);
        ExecutedRewriteCandidate selectedCandidate = decision.selectedCandidate();
        UUID selectedCandidateId = selectedCandidate == null ? null : candidateIds.get(selectedCandidate.index());
        for (ExecutedRewriteCandidate candidate : scoredCandidates) {
            boolean adopted = selectedCandidate != null && selectedCandidate.index() == candidate.index();
            traces.adoption(onlineQueryId, route, candidateIds.get(candidate.index()), adopted,
                    adopted ? null : decision.rejectedReason());
        }
        long decisionLatency = responses.elapsedMs(stageStart);

        stageStart = System.nanoTime();
        List<RetrievalDoc> reranked = decision.finalRetrieved();
        traces.finalDocs(onlineQueryId, chat, route, rawRetrieval, decision, selectedCandidateId);
        long rerankLatency = responses.elapsedMs(stageStart);

        stageStart = System.nanoTime();
        AnswerDraft answerDraft = responses.buildAnswer(
                rawQuery,
                decision.finalQuery(),
                config.displayName(),
                reranked
        );
        traces.answer(onlineQueryId, answerDraft);
        long answerLatency = responses.elapsedMs(stageStart);

        Map<String, Long> latencyBreakdown = Map.of(
                "queryRouterMs", route.latencyMs(),
                "createOnlineQueryMs", createQueryLatency,
                "memoryLookupMs", memoryLatency,
                "rawRetrievalMs", rawRetrievalLatency,
                "candidateGenerationMs", candidateLatency,
                "rewriteDecisionMs", decisionLatency,
                "rerankMs", rerankLatency,
                "answerGenerationMs", answerLatency,
                "totalMs", java.time.Duration.between(started, Instant.now()).toMillis()
        );
        traces.complete(onlineQueryId, chat, route, memoryCandidates, rawRetrieval, decision, scoredCandidates,
                candidateIds, latencyBreakdown);

        return new ChatDtos.AskResponse(
                onlineQueryId,
                answerDraft.answerText(),
                decision.finalQuery(),
                rawQuery,
                decision.rewriteApplied(),
                toRewriteDtos(scoredCandidates, candidateIds, selectedCandidate),
                responses.toScoredDocs(decision.finalRetrieved()),
                responses.toScoredDocs(reranked),
                memoryTopNJson,
                answerDraft.modelName(),
                answerDraft.citedDocumentIds(),
                answerDraft.citedChunkIds(),
                config,
                latencyBreakdown,
                null
        );
    }

    private List<RewriteDtos.RewriteCandidateDto> toRewriteDtos(
            List<ExecutedRewriteCandidate> candidates,
            Map<Integer, UUID> candidateIds,
            ExecutedRewriteCandidate selectedCandidate
    ) {
        return candidates.stream()
                .map(candidate -> {
                    boolean adopted = selectedCandidate != null && selectedCandidate.index() == candidate.index();
                    return new RewriteDtos.RewriteCandidateDto(
                            candidateIds.get(candidate.index()),
                            candidate.label(),
                            candidate.query(),
                            candidate.confidence(),
                            adopted,
                            selectedCandidate != null && !adopted ? "not_selected" : null,
                            objectMapper.valueToTree(candidate.rerankedDocs()),
                            scoreBreakdown(objectMapper, candidate.rerankedDocs(), List.of())
                    );
                })
                .toList();
    }
}
