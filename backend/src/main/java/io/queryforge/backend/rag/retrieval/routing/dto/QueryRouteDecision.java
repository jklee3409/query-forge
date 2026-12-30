package io.queryforge.backend.rag.retrieval.routing.dto;

import io.queryforge.backend.rag.retrieval.routing.model.QueryStrategy;

import java.util.LinkedHashMap;
import java.util.Map;

public record QueryRouteDecision(
        QueryStrategy strategy,
        String reason,
        boolean routerEnabled,
        boolean fallbackAllowed,
        boolean fallbackApplied,
        String fallbackReason,
        String effectiveMode,
        String rewriteQueryProfile,
        boolean anchorInjectionEnabled,
        Map<String, Object> metadata
) {
    public QueryRouteDecision {
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }

    public QueryRouteDecision withFallbackApplied(String fallbackReason) {
        return new QueryRouteDecision(
                strategy,
                reason,
                routerEnabled,
                fallbackAllowed,
                true,
                fallbackReason,
                effectiveMode,
                rewriteQueryProfile,
                anchorInjectionEnabled,
                metadata
        );
    }

    public QueryRouteDecision withLatency(long latencyMs) {
        return withMetadata("latencyMs", latencyMs);
    }

    /** Only recorded with the decision. The router does not use it. */
    public QueryRouteDecision withRawRetrievalConfidence(double rawRetrievalConfidence) {
        return withMetadata("rawRetrievalConfidence", rawRetrievalConfidence);
    }

    private QueryRouteDecision withMetadata(String name, Object value) {
        Map<String, Object> updated = new LinkedHashMap<>(metadata);
        updated.put(name, value);
        return new QueryRouteDecision(
                strategy,
                reason,
                routerEnabled,
                fallbackAllowed,
                fallbackApplied,
                fallbackReason,
                effectiveMode,
                rewriteQueryProfile,
                anchorInjectionEnabled,
                updated
        );
    }
}
