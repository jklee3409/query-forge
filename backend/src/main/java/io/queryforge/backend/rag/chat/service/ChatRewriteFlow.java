package io.queryforge.backend.rag.chat.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.queryforge.backend.rag.chat.service.ChatRequestPreparer.PreparedChat;
import io.queryforge.backend.rag.chat.service.ChatRouting.ChatRoute;
import io.queryforge.backend.rag.retrieval.execution.dto.RetrievalExecutionDtos.ExecutedRewriteCandidate;
import io.queryforge.backend.rag.retrieval.execution.dto.RetrievalExecutionDtos.RetrievalMaterial;
import io.queryforge.backend.rag.retrieval.execution.dto.RetrievalExecutionDtos.RewriteExecutionRequest;
import io.queryforge.backend.rag.retrieval.execution.service.RagRetrievalExecutionService;
import io.queryforge.backend.rag.retrieval.memory.model.MemoryCandidate;
import io.queryforge.backend.rag.retrieval.rewrite.dto.RewriteDtos;
import io.queryforge.backend.rag.retrieval.rewrite.policy.RewriteDecisionPolicy;
import io.queryforge.backend.rag.retrieval.rewrite.policy.RewriteDecisionPolicy.Decision;
import io.queryforge.backend.rag.retrieval.rewrite.service.RewriteDomainContext;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Searches with the rewritten questions and decides whether one of them replaces the original question. */
@Component
@RequiredArgsConstructor
class ChatRewriteFlow {

    private final RagRetrievalExecutionService ragRetrievalExecutionService;
    private final ChatTraceRecorder traces;
    private final ObjectMapper objectMapper;

    RewriteCandidates search(
            UUID onlineQueryId, PreparedChat chat, ChatRoute route, List<MemoryCandidate> memories, double denseHint
    ) {
        List<ExecutedRewriteCandidate> candidates = new ArrayList<>();
        Map<Integer, UUID> storedIds = new HashMap<>();
        if (route.rawOnly() || !RewriteDecisionPolicy.usesRewriteCandidates(chat.mode())) {
            return new RewriteCandidates(candidates, storedIds);
        }
        boolean selective = route.selectiveRewrite(chat.mode());
        boolean anchorAware = !selective && route.anchorAware();
        RewriteExecutionRequest request = new RewriteExecutionRequest(
                chat.rawQuery(),
                chat.sessionContext(),
                memories,
                chat.settings().rewriteCandidateCount(),
                route.decision().rewriteQueryProfile(),
                RewriteDomainContext.create(objectMapper, chat.config()),
                chat.settings().retrievalTopK(),
                chat.settings().rerankTopN(),
                chat.config().domainId(),
                chat.retrievalRuntime(),
                denseHint,
                anchorAware
        );
        if (selective || anchorAware) {
            candidates.addAll(ragRetrievalExecutionService.executeRewrite(request).candidates());
            for (ExecutedRewriteCandidate candidate : candidates) {
                storedIds.put(candidate.index(), traces.candidate(onlineQueryId, chat, route, memories, candidate));
            }
            return new RewriteCandidates(candidates, storedIds);
        }
        // This path records each completed candidate before executing the next.
        List<RewriteDtos.CandidateTemplate> templates = ragRetrievalExecutionService.generateRewriteCandidates(request);
        for (int index = 0; index < templates.size(); index++) {
            ExecutedRewriteCandidate candidate =
                    ragRetrievalExecutionService.executeCandidate(request, index + 1, templates.get(index));
            storedIds.put(candidate.index(), traces.candidate(onlineQueryId, chat, route, memories, candidate));
            candidates.add(candidate);
        }
        return new RewriteCandidates(candidates, storedIds);
    }

    RewriteOutcome decide(
            UUID onlineQueryId, PreparedChat chat, ChatRoute route, List<MemoryCandidate> memories,
            RetrievalMaterial raw, RewriteCandidates candidates
    ) {
        RetrievalMaterial memoryRetrieval = null;
        if (!route.rawOnly() && !memories.isEmpty() && RewriteDecisionPolicy.usesMemoryQuery(chat.mode())) {
            memoryRetrieval = ragRetrievalExecutionService.executeMemoryRetrieval(
                    memories.getFirst(), raw.rerankedDocs().size(), chat.config().domainId(), chat.retrievalRuntime()
            );
        }
        Decision decision = route.rawOnly()
                ? RewriteDecisionPolicy.routerRawOnly(raw, route.decision())
                : RewriteDecisionPolicy.decide(chat.mode(), raw, candidates.executed(),
                        chat.settings().rewriteThreshold(), memoryRetrieval);
        RewriteOutcome outcome = new RewriteOutcome(decision, candidates);
        for (ExecutedRewriteCandidate candidate : candidates.executed()) {
            boolean adopted = outcome.adopted(candidate);
            traces.adoption(onlineQueryId, route, candidates.storedId(candidate), adopted,
                    adopted ? null : decision.rejectedReason());
        }
        return outcome;
    }

    /** {@code storedIds} maps a candidate's index to its row in rewrite_candidates. */
    record RewriteCandidates(List<ExecutedRewriteCandidate> executed, Map<Integer, UUID> storedIds) {

        UUID storedId(ExecutedRewriteCandidate candidate) {
            return storedIds.get(candidate.index());
        }
    }

    record RewriteOutcome(Decision decision, RewriteCandidates candidates) {

        boolean adopted(ExecutedRewriteCandidate candidate) {
            ExecutedRewriteCandidate selected = decision.selectedCandidate();
            return selected != null && selected.index() == candidate.index();
        }

        UUID selectedId() {
            return decision.selectedCandidate() == null ? null : candidates.storedId(decision.selectedCandidate());
        }
    }
}
