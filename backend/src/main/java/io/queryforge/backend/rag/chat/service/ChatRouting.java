package io.queryforge.backend.rag.chat.service;

import io.queryforge.backend.rag.chat.exception.ChatUnavailableException;
import io.queryforge.backend.rag.chat.exception.ChatUnavailableException.Reason;
import io.queryforge.backend.rag.chat.service.ChatRequestPreparer.PreparedChat;
import io.queryforge.backend.rag.retrieval.execution.dto.RetrievalExecutionDtos.NonAgenticExecutionKind;
import io.queryforge.backend.rag.retrieval.routing.dto.QueryRouteContext;
import io.queryforge.backend.rag.retrieval.routing.dto.QueryRouteDecision;
import io.queryforge.backend.rag.retrieval.routing.model.QueryStrategy;
import io.queryforge.backend.rag.retrieval.routing.service.QueryRouteContexts;
import io.queryforge.backend.rag.retrieval.routing.service.QueryStrategyRouter;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Asks the router once from the question alone, and again when the memory lookup is done. */
@Component
@RequiredArgsConstructor
class ChatRouting {

    private final QueryStrategyRouter queryStrategyRouter;

    ChatRoute start(PreparedChat chat) {
        long started = System.nanoTime();
        QueryRouteContext context = QueryRouteContexts.initialRouteContext(
                chat.rawQuery(), chat.config(), chat.readiness(), chat.mode(), chat.rewriteQueryProfile(), false
        );
        ChatRoute route = route(context, 0L, started);
        // Only the router can fall back to a raw search when the memory is not ready.
        if (!route.decision().routerEnabled() && !chat.rawOnlyMode() && !chat.readiness().readyForRewrite()) {
            throw new ChatUnavailableException(Reason.NOT_READY, chat.readiness().blockingReasons());
        }
        return route;
    }

    ChatRoute refine(ChatRoute route, boolean memoryAvailable) {
        return route(route.context().withMemoryAvailability(memoryAvailable), route.latencyMs(), System.nanoTime());
    }

    private ChatRoute route(QueryRouteContext context, long earlierMs, long started) {
        QueryRouteDecision decision = queryStrategyRouter.route(context);
        long latencyMs = earlierMs + (System.nanoTime() - started) / 1_000_000L;
        return new ChatRoute(context, decision.withLatency(latencyMs), latencyMs);
    }

    record ChatRoute(QueryRouteContext context, QueryRouteDecision decision, long latencyMs) {

        /** False without a router, also when the mode itself is raw_only. */
        boolean rawOnly() {
            return decision.routerEnabled() && decision.strategy() == QueryStrategy.RAW_ONLY;
        }

        boolean agentic() {
            return decision.routerEnabled() && decision.strategy() == QueryStrategy.AGENTIC_MULTI_QUERY;
        }

        boolean anchorAware() {
            return decision.strategy() == QueryStrategy.ANCHOR_AWARE_REWRITE || decision.anchorInjectionEnabled();
        }

        boolean selectiveRewrite(String mode) {
            boolean selected = decision.routerEnabled()
                    ? decision.strategy() == QueryStrategy.SYNTHETIC_SELECTIVE_REWRITE
                    : mode.startsWith("selective_rewrite");
            return selected && !decision.anchorInjectionEnabled();
        }

        NonAgenticExecutionKind rewriteKind() {
            return anchorAware() ? NonAgenticExecutionKind.ANCHOR_AWARE_REWRITE : NonAgenticExecutionKind.SELECTIVE_REWRITE;
        }

        ChatRoute withRawConfidence(double confidence) {
            return new ChatRoute(context, decision.withRawRetrievalConfidence(confidence), latencyMs);
        }
    }
}
