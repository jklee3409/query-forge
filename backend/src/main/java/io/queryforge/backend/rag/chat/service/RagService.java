package io.queryforge.backend.rag.chat.service;

import io.micrometer.core.instrument.MeterRegistry;
import io.queryforge.backend.rag.chat.dto.ChatDtos;
import io.queryforge.backend.rag.chat.service.ChatResponseAssembler.AnswerDraft;
import io.queryforge.backend.rag.chat.service.ChatRequestPreparer.PreparedChat;
import io.queryforge.backend.rag.chat.service.ChatRewriteFlow.RewriteCandidates;
import io.queryforge.backend.rag.chat.service.ChatRewriteFlow.RewriteOutcome;
import io.queryforge.backend.rag.chat.service.ChatRouting.ChatRoute;
import io.queryforge.backend.rag.retrieval.candidate.service.DomainScopedRetrievalService;
import io.queryforge.backend.rag.retrieval.execution.dto.RetrievalExecutionDtos.RawRetrievalRequest;
import io.queryforge.backend.rag.retrieval.execution.dto.RetrievalExecutionDtos.RetrievalMaterial;
import io.queryforge.backend.rag.retrieval.execution.service.RagRetrievalExecutionService;
import io.queryforge.backend.rag.retrieval.memory.model.MemoryCandidate;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.UUID;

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
    private final MeterRegistry meterRegistry;

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ChatDtos.AskResponse ask(ChatDtos.AskRequest request) {
        PreparedChat chat = requestPreparer.prepare(request);
        ChatRoute route = routing.start(chat);
        ChatTimings timings = new ChatTimings();
        timings.set("queryRouterMs", route.latencyMs());

        long stepStarted = System.nanoTime();
        UUID onlineQueryId = traces.start(chat, route);
        timings.record("createOnlineQueryMs", stepStarted);
        try {
            return answer(onlineQueryId, chat, route, timings);
        } catch (RuntimeException exception) {
            traces.failed(onlineQueryId, exception);
            throw exception;
        } finally {
            timings.publish(meterRegistry);
        }
    }

    private ChatDtos.AskResponse answer(UUID onlineQueryId, PreparedChat chat, ChatRoute route, ChatTimings timings) {
        long stepStarted = System.nanoTime();
        String embedding = domainScopedRetrievalService.embeddingLiteral(chat.rawQuery(), chat.retrievalRuntime());
        List<MemoryCandidate> memories = route.rawOnly() ? List.of() : findMemories(chat, embedding);
        timings.record("memoryLookupMs", stepStarted);

        if (route.agentic()) {
            route = routing.refine(route, !memories.isEmpty());
            timings.set("queryRouterMs", route.latencyMs());
        }
        if (route.agentic() || chat.agenticMode()) {
            return agenticChatService.askAgentic(onlineQueryId, chat, route, memories, timings);
        }

        double denseHint = memories.isEmpty() ? 0.0d : memories.getFirst().similarity();
        RetrievalMaterial raw = searchRawQuery(chat, embedding, denseHint);
        timings.set("rawRetrievalMs", raw.latencyMs());
        traces.rawRetrieval(onlineQueryId, chat, route, raw);
        if (route.decision().routerEnabled() && !route.rawOnly()) {
            route = routing.refine(route, !memories.isEmpty()).withRawConfidence(raw.confidence());
            timings.set("queryRouterMs", route.latencyMs());
        }

        stepStarted = System.nanoTime();
        RewriteCandidates candidates = rewriteFlow.search(onlineQueryId, chat, route, memories, denseHint);
        timings.record("candidateGenerationMs", stepStarted);

        stepStarted = System.nanoTime();
        RewriteOutcome outcome = rewriteFlow.decide(onlineQueryId, chat, route, memories, raw, candidates);
        timings.record("rewriteDecisionMs", stepStarted);

        stepStarted = System.nanoTime();
        traces.finalDocs(onlineQueryId, chat, route, raw, outcome);
        timings.record("rerankMs", stepStarted);

        stepStarted = System.nanoTime();
        AnswerDraft answer = responses.buildAnswer(chat.rawQuery(), outcome.decision().finalQuery(),
                chat.config().displayName(), outcome.decision().finalRetrieved());
        traces.answer(onlineQueryId, answer);
        timings.record("answerGenerationMs", stepStarted);

        Map<String, Long> latencyBreakdown = timings.finish();
        traces.complete(onlineQueryId, chat, route, memories, raw, outcome, latencyBreakdown);
        return responses.toResponse(onlineQueryId, chat, memories, outcome, answer, latencyBreakdown);
    }

    private List<MemoryCandidate> findMemories(PreparedChat chat, String embedding) {
        return domainScopedRetrievalService.findMemoryCandidates(
                chat.rawQuery(),
                embedding,
                chat.settings().memoryTopN(),
                chat.memoryPreset(),
                chat.config(),
                chat.retrievalRuntime()
        );
    }

    private RetrievalMaterial searchRawQuery(PreparedChat chat, String embedding, double denseHint) {
        return ragRetrievalExecutionService.executeRawRetrieval(
                new RawRetrievalRequest(
                        chat.rawQuery(),
                        embedding,
                        chat.settings().retrievalTopK(),
                        chat.settings().rerankTopN(),
                        chat.config().domainId(),
                        chat.retrievalRuntime()
                ),
                denseHint
        );
    }
}
