package io.queryforge.backend.agent.analysis.dto;

import com.fasterxml.jackson.databind.JsonNode;
import io.queryforge.backend.admin.console.evaluation.run.dto.RagTestDtos;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class ExperimentAnalysisDtos {

    private ExperimentAnalysisDtos() {
    }

    /** One stored run with the configuration it was started with. */
    public record StoredExperiment(
            UUID runId,
            String label,
            String status,
            UUID domainId,
            UUID datasetId,
            String datasetName,
            JsonNode generationStrategies,
            String gatingPreset,
            Instant createdAt,
            Instant finishedAt,
            JsonNode config,
            JsonNode metrics
    ) {
    }

    /**
     * One stored query result. {@code rank} is the first expected chunk within the top 10, or null when absent.
     * {@code expectedChunkIds} comes from the sample as it is now, so it can differ from what the run was scored
     * against when {@code queryIsCurrent} is false.
     */
    public record StoredQueryResult(
            String sampleId,
            String mode,
            String query,
            String finalQuery,
            boolean rewriteApplied,
            boolean rewriteFailed,
            double ndcg,
            double mrr,
            Integer rank,
            Double rawNdcg,
            Double rawMrr,
            RewriteModel rewriteModel,
            boolean queryIsCurrent,
            List<String> expectedChunkIds,
            List<String> retrievedChunkIds
    ) {
    }

    /** The model that was called for a rewrite. Runs recorded before it was stored have none. */
    public record RewriteModel(String provider, String model, String transport) {
    }

    /** {@code truncated} is true when more items exist than were returned. */
    public record Page<T>(List<T> items, int totalCount, boolean truncated) {
    }

    public record ModeScore(
            String mode,
            Double recallAt5,
            Double hitAt5,
            Double mrrAt10,
            Double ndcgAt10,
            Double rewriteAdoptionRate
    ) {
    }

    public record ExperimentSummary(
            UUID runId,
            String label,
            String status,
            UUID domainId,
            UUID datasetId,
            String datasetName,
            JsonNode generationStrategies,
            String gatingPreset,
            String snapshotId,
            Instant createdAt,
            Instant finishedAt,
            RagTestDtos.RewriteValidity rewriteValidity,
            List<ModeScore> scores
    ) {
    }

    public record ExperimentDetail(
            ExperimentSummary experiment,
            Map<String, JsonNode> settings,
            String experimentKey,
            String experimentRunId
    ) {
    }

    public record MetricChange(String metric, Double base, Double target, Double delta) {
    }

    /** {@code questionChanged} counts samples left out because the two runs asked different questions under one ID. */
    public record ModeComparison(
            String mode,
            int comparedQueries,
            int onlyInBase,
            int onlyInTarget,
            int questionChanged,
            int improved,
            int regressed,
            int unchanged,
            List<MetricChange> metrics
    ) {
    }

    public record SettingChange(String variable, String key, JsonNode base, JsonNode target) {
    }

    /**
     * {@code singleVariable} is null when some settings were recorded for only one of the runs, because a second
     * difference cannot be ruled out.
     */
    public record SettingComparison(
            Boolean singleVariable,
            List<String> variables,
            Page<SettingChange> changes,
            List<String> recordedInOneRunOnly
    ) {
    }

    public record AnalysisWarning(String code, String message) {
    }

    public record ExperimentReference(
            UUID runId,
            String label,
            String snapshotId,
            String rewriteValidity,
            List<RewriteModel> rewriteModels
    ) {
    }

    public record ExperimentComparisonResult(
            ExperimentReference base,
            ExperimentReference target,
            UUID datasetId,
            String datasetName,
            List<ModeComparison> modes,
            SettingComparison settings,
            List<AnalysisWarning> warnings
    ) {
    }

    public record QueryOutcome(
            String finalQuery,
            boolean rewriteApplied,
            Integer expectedChunkRank,
            double ndcgAt10,
            double mrrAt10,
            List<String> topChunkIds
    ) {
    }

    public record QueryChange(
            String sampleId,
            String query,
            double ndcgDelta,
            double mrrDelta,
            QueryOutcome base,
            QueryOutcome target,
            List<String> expectedChunkIds,
            boolean expectedChunksMayDiffer,
            List<String> observations
    ) {
    }

    public record RegressedQueries(
            UUID baseRunId,
            UUID targetRunId,
            String mode,
            int questionChanged,
            Page<QueryChange> queries
    ) {
    }
}
