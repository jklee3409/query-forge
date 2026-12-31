package io.queryforge.backend.agent.domainbuild.dto;

import com.fasterxml.jackson.databind.JsonNode;
import io.queryforge.backend.agent.domainbuild.model.BuildPlan.Estimate;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class DomainBuildDtos {

    private DomainBuildDtos() {
    }

    /** @param allowPrefixes null collects the pages under the folder of the start URL */
    public record SiteRegistration(
            String domainKey,
            String displayName,
            String url,
            List<String> allowPrefixes,
            Integer maxPages,
            Boolean collectionPermitted
    ) {
    }

    public record SiteView(UUID domainId, String domainKey, String displayName, String url) {
    }

    /** @param requestKey the same key starts a build only once */
    public record BuildStartRequest(String requestKey) {
    }

    /** Null keeps the current value. An empty list of paths excludes nothing. */
    public record PlanChangeRequest(
            Integer chunkCount,
            Integer queriesPerChunk,
            String llmModel,
            Double utilityThreshold,
            Double finalScoreThreshold,
            List<String> excludedPaths,
            Boolean redoOldQuestions
    ) {
    }

    /** @param planHash the hash of the plan the administrator saw */
    public record ApproveRequest(String planHash) {
    }

    public record BuildView(
            UUID buildId,
            UUID domainId,
            String status,
            String failedStep,
            String errorCode,
            String errorMessage,
            boolean canCancel,
            boolean canRetry,
            List<StepView> steps,
            ApprovalView approval,
            BigDecimal costUsd,
            String approvalUrl,
            String createdBy,
            Instant createdAt,
            Instant updatedAt,
            Instant finishedAt
    ) {
    }

    /** @param progress the steps of the collection run; empty for LLM jobs, which count calls instead */
    public record StepView(
            String name,
            String status,
            UUID pipelineRunId,
            UUID llmJobId,
            List<RunStepView> progress,
            Integer llmCalls,
            Integer expectedLlmCalls,
            Integer maxLlmCalls,
            BigDecimal costUsd,
            JsonNode result,
            String errorMessage,
            Instant startedAt,
            Instant finishedAt
    ) {
    }

    public record RunStepView(String name, String status) {
    }

    public record ApprovalView(
            String status,
            String planHash,
            Instant expiresAt,
            String decidedBy,
            Instant decidedAt,
            String kind,
            String strategy,
            String llmModel,
            int chunkCount,
            int maxChunkCount,
            int queriesPerChunk,
            int maxQueriesPerChunk,
            int queryCount,
            double utilityThreshold,
            double finalScoreThreshold,
            List<String> excludedPaths,
            boolean redoOldQuestions,
            Estimate generation,
            Estimate gating,
            Estimate total,
            BudgetView budget,
            PreviousBuildView previous
    ) {
    }

    /** Today's cost against the daily limit. Not part of the approved plan because it changes with every call. */
    public record BudgetView(
            BigDecimal dailyLimitUsd,
            BigDecimal usedTodayUsd,
            BigDecimal remainingUsd,
            boolean expectedCostOverRemaining,
            String timezone
    ) {
    }

    /** The last finished build of the domain, shown before a larger one is approved. */
    public record PreviousBuildView(UUID buildId, int generatedQueries, int acceptedQueries, BigDecimal costUsd) {
    }
}
