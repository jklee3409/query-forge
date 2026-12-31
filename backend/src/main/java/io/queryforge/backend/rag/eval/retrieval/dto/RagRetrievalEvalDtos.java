package io.queryforge.backend.rag.eval.retrieval.dto;

import com.fasterxml.jackson.databind.JsonNode;
import io.queryforge.backend.rag.retrieval.execution.dto.RagLlmCallCount;
import io.queryforge.backend.rag.retrieval.execution.model.RagPersistPolicy;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

public final class RagRetrievalEvalDtos {

    private RagRetrievalEvalDtos() {
    }

    public record RagRetrievalEvalRequest(
            UUID domainId,
            String query,
            String forcedMode,
            Integer topK,
            RagPersistPolicy persistPolicy,
            Boolean answerGeneration,
            Boolean includeTrace,
            Boolean includeScores,
            Boolean includeMetadata,
            JsonNode runtimeConfig
    ) {
        public RagRetrievalEvalRequest {
            forcedMode = normalizeMode(forcedMode);
            persistPolicy = persistPolicy == null ? RagPersistPolicy.NONE : persistPolicy;
            answerGeneration = answerGeneration != null && answerGeneration;
            includeTrace = includeTrace != null && includeTrace;
            includeScores = includeScores == null || includeScores;
            includeMetadata = includeMetadata != null && includeMetadata;
        }

        public RagRetrievalEvalRequest(
                UUID domainId,
                String query,
                String forcedMode,
                Integer topK,
                RagPersistPolicy persistPolicy,
                Boolean answerGeneration,
                Boolean includeTrace,
                Boolean includeScores,
                Boolean includeMetadata
        ) {
            this(
                    domainId,
                    query,
                    forcedMode,
                    topK,
                    persistPolicy,
                    answerGeneration,
                    includeTrace,
                    includeScores,
                    includeMetadata,
                    null
            );
        }
    }

    public record RagRetrievalEvalResponse(
            UUID domainId,
            String query,
            String finalQuery,
            String forcedMode,
            String selectedMode,
            List<String> retrievedChunkIds,
            List<RagRetrievalEvalDoc> retrievedDocs,
            RagEvalTrace trace,
            RagLlmCallCount llmCallCount,
            Long latencyMs,
            boolean persisted,
            RagPersistPolicy persistPolicy,
            List<String> warnings,
            RagRewriteRule rewriteRule,
            RagEvalCondition condition
    ) {
        public RagRetrievalEvalResponse {
            retrievedChunkIds = retrievedChunkIds == null ? List.of() : List.copyOf(retrievedChunkIds);
            retrievedDocs = retrievedDocs == null ? List.of() : List.copyOf(retrievedDocs);
            llmCallCount = llmCallCount == null ? RagLlmCallCount.zero() : llmCallCount;
            persistPolicy = persistPolicy == null ? RagPersistPolicy.NONE : persistPolicy;
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
        }
    }

    public record RagRetrievalEvalDoc(
            String chunkId,
            String documentId,
            String title,
            String contentPreview,
            Double score,
            int rank
    ) {
    }

    /** The rule that could adopt a rewrite. The response has none when the search never considers a rewrite. */
    public record RagRewriteRule(
            String name,
            int version,
            Double threshold
    ) {
    }

    /**
     * What the search really used, so that a result cannot be filed under a condition that never ran.
     * {@code anchors} is null for the agentic search because each subquery decides on its own.
     * {@code rewriteModel} is null when no model was called.
     */
    public record RagEvalCondition(
            boolean rewrite,
            boolean memory,
            int memoryCount,
            Boolean anchors,
            String gatingPreset,
            List<UUID> sourceGatingBatchIds,
            List<UUID> sourceGatingRunIds,
            String retrieverMode,
            String embeddingModel,
            String rerankerModel,
            String rewriteModel
    ) {
    }

    public record RagEvalTrace(
            String routeDecision,
            JsonNode retrievalTrace
    ) {
    }

    private static String normalizeMode(String value) {
        if (value == null || value.isBlank()) {
            return "strategy_router";
        }
        return value.trim().toLowerCase(Locale.ROOT).replace("-", "_");
    }
}
