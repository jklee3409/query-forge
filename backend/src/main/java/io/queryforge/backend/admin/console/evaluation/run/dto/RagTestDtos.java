package io.queryforge.backend.admin.console.evaluation.run.dto;

import com.fasterxml.jackson.databind.JsonNode;
import io.queryforge.backend.admin.console.evaluation.anchor.dto.RagRewriteAnchorDtos;
import io.queryforge.backend.admin.console.runtime.dto.AdminRuntimeOptionsDtos.RetrieverConfigRequest;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class RagTestDtos {

    private RagTestDtos() {
    }

    public record RagTestRunRequest(
            UUID datasetId,
            UUID domainId,
            String evalQueryLanguage,
            String runName,
            List<String> methodCodes,
            Boolean syntheticFreeBaseline,
            List<UUID> generationBatchIds,
            UUID sourceGatingBatchId,
            Boolean stageCutoffEnabled,
            String stageCutoffLevel,
            Map<String, UUID> comparisonGatingBatchIds,
            Boolean officialRun,
            String officialComparisonType,
            Boolean gatingApplied,
            String gatingPreset,
            Boolean rewriteEnabled,
            Boolean selectiveRewrite,
            Boolean useSessionContext,
            Boolean routerEnabled,
            String forcedRetrievalMode,
            Boolean agenticMultiQueryEnabled,
            String rewriteRetrievalStrategy,
            Boolean rewriteAnchorInjectionEnabled,
            Boolean multiSourceAnchorExpansionEnabled,
            String rewriteQueryProfile,
            String rewriteFailurePolicy,
            String llmModel,
            String rewriteLlmModel,
            Integer topK,
            Double threshold,
            String retrievalBackend,
            Integer retrievalTopK,
            Integer rerankTopN,
            Integer memoryTopN,
            Integer rewriteCandidateCount,
            Integer agenticMaxSubqueries,
            Integer agenticRrfK,
            RetrieverConfigRequest retrieverConfig,
            String createdBy
    ) {
    }

    public record RagTestRunRow(
            UUID ragTestRunId,
            String runLabel,
            String status,
            UUID datasetId,
            String datasetName,
            JsonNode generationMethodCodes,
            JsonNode generationBatchIds,
            Boolean gatingApplied,
            String gatingPreset,
            Boolean stageCutoffEnabled,
            String stageCutoffLevel,
            Boolean rewriteEnabled,
            Boolean selectiveRewrite,
            Boolean useSessionContext,
            Boolean rewriteAnchorInjectionEnabled,
            Boolean multiSourceAnchorExpansionEnabled,
            Integer retrievalTopK,
            Double threshold,
            Integer totalStageCount,
            Integer completedStageCount,
            Double estimatedSecondsPerStage,
            Long estimatedRemainingSeconds,
            Instant startedAt,
            Instant finishedAt,
            JsonNode metricsJson,
            RewriteValidity rewriteValidity
    ) {
        public RagTestRunRow withMetricsJson(JsonNode nextMetricsJson, RewriteValidity nextRewriteValidity) {
            return new RagTestRunRow(
                    ragTestRunId,
                    runLabel,
                    status,
                    datasetId,
                    datasetName,
                    generationMethodCodes,
                    generationBatchIds,
                    gatingApplied,
                    gatingPreset,
                    stageCutoffEnabled,
                    stageCutoffLevel,
                    rewriteEnabled,
                    selectiveRewrite,
                    useSessionContext,
                    rewriteAnchorInjectionEnabled,
                    multiSourceAnchorExpansionEnabled,
                    retrievalTopK,
                    threshold,
                    totalStageCount,
                    completedStageCount,
                    estimatedSecondsPerStage,
                    estimatedRemainingSeconds,
                    startedAt,
                    finishedAt,
                    nextMetricsJson,
                    nextRewriteValidity
            );
        }
    }

    /**
     * Whether every query that needed an LLM rewrite got one: {@code clean}, {@code degraded},
     * {@code not_applicable} or {@code unknown}. The counts are null when they are unknown.
     */
    public record RewriteValidity(
            String status,
            Integer targetCount,
            Integer succeededCount,
            Integer failedCount,
            Integer unattemptedCount
    ) {
    }

    public record RagTestRunDetail(
            RagTestRunRow run,
            JsonNode summary,
            JsonNode anchorSummary,
            List<RagTestResultDetailRow> details
    ) {
    }

    public record RagTestResultDetailRow(
            UUID detailId,
            UUID ragTestRunId,
            String sampleId,
            String queryCategory,
            String rawQuery,
            String rewriteQuery,
            Boolean rewriteApplied,
            JsonNode memoryCandidates,
            JsonNode rewriteCandidates,
            JsonNode retrievedChunks,
            JsonNode metricContribution,
            Boolean hitTarget,
            List<RagRewriteAnchorDtos.RagRewriteAnchorEvalRow> anchorEvaluations
    ) {
        public RagTestResultDetailRow withAnchorEvaluations(List<RagRewriteAnchorDtos.RagRewriteAnchorEvalRow> nextAnchorEvaluations) {
            return new RagTestResultDetailRow(
                    detailId,
                    ragTestRunId,
                    sampleId,
                    queryCategory,
                    rawQuery,
                    rewriteQuery,
                    rewriteApplied,
                    memoryCandidates,
                    rewriteCandidates,
                    retrievedChunks,
                    metricContribution,
                    hitTarget,
                    nextAnchorEvaluations
            );
        }
    }

    public record RagCompareResponse(
            UUID datasetId,
            List<RagTestRunRow> runs
    ) {
    }
}
