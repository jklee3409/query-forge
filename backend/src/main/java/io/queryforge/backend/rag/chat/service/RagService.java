package io.queryforge.backend.rag.chat.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.queryforge.backend.rag.chat.dto.ChatDtos;
import io.queryforge.backend.rag.chat.service.ChatResponseAssembler.AgenticSettings;
import io.queryforge.backend.rag.chat.service.ChatResponseAssembler.AnswerDraft;
import io.queryforge.backend.rag.chat.service.ChatRequestPreparer.PreparedChat;
import io.queryforge.backend.rag.chat.service.ChatRewriteFlow.RewriteCandidates;
import io.queryforge.backend.rag.chat.service.ChatRewriteFlow.RewriteOutcome;
import io.queryforge.backend.rag.chat.service.ChatRouting.ChatRoute;
import io.queryforge.backend.rag.retrieval.agentic.dto.AgenticExecutionDtos.AgenticExecutionRequest;
import io.queryforge.backend.rag.retrieval.candidate.dto.RetrievalDtos;
import io.queryforge.backend.rag.retrieval.candidate.service.DomainScopedRetrievalService;
import io.queryforge.backend.rag.retrieval.execution.dto.RetrievalExecutionDtos.RawRetrievalRequest;
import io.queryforge.backend.rag.retrieval.execution.dto.RetrievalExecutionDtos.RetrievalMaterial;
import io.queryforge.backend.rag.retrieval.execution.model.RagPersistPolicy;
import io.queryforge.backend.rag.retrieval.execution.service.RagRetrievalExecutionService;
import io.queryforge.backend.rag.retrieval.memory.model.MemoryCandidate;
import io.queryforge.backend.rag.retrieval.rewrite.policy.RewriteDecisionPolicy.Decision;
import io.queryforge.backend.rag.runtime.configuration.dto.ChatConfigDtos;
import io.queryforge.backend.rag.runtime.configuration.model.RagExecutionSettings;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.queryforge.backend.rag.retrieval.rewrite.service.RewriteScoring.confidence;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class RagService {

    private final ChatRequestPreparer requestPreparer;
    private final ChatRouting routing;
    private final ChatRewriteFlow rewriteFlow;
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

        stageStart = System.nanoTime();
        RewriteCandidates candidates = rewriteFlow.search(onlineQueryId, chat, route, memoryCandidates, rawDense);
        long candidateLatency = responses.elapsedMs(stageStart);

        stageStart = System.nanoTime();
        RewriteOutcome outcome = rewriteFlow.decide(onlineQueryId, chat, route, memoryCandidates, rawRetrieval, candidates);
        Decision decision = outcome.decision();
        long decisionLatency = responses.elapsedMs(stageStart);

        stageStart = System.nanoTime();
        traces.finalDocs(onlineQueryId, chat, route, rawRetrieval, outcome);
        long rerankLatency = responses.elapsedMs(stageStart);

        stageStart = System.nanoTime();
        AnswerDraft answerDraft = responses.buildAnswer(
                rawQuery,
                decision.finalQuery(),
                config.displayName(),
                decision.finalRetrieved()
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
        traces.complete(onlineQueryId, chat, route, memoryCandidates, rawRetrieval, outcome, latencyBreakdown);

        return new ChatDtos.AskResponse(
                onlineQueryId,
                answerDraft.answerText(),
                decision.finalQuery(),
                rawQuery,
                decision.rewriteApplied(),
                responses.toRewriteDtos(outcome),
                responses.toScoredDocs(decision.finalRetrieved()),
                responses.toScoredDocs(decision.finalRetrieved()),
                memoryTopNJson,
                answerDraft.modelName(),
                answerDraft.citedDocumentIds(),
                answerDraft.citedChunkIds(),
                config,
                latencyBreakdown,
                null
        );
    }
}
