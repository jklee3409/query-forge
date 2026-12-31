package io.queryforge.backend.agent.domainbuild.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.queryforge.backend.admin.console.configuration.service.ConsoleExperimentConfig;
import io.queryforge.backend.admin.console.gating.dto.GatingDtos.GatingBatchRow;
import io.queryforge.backend.admin.console.gating.dto.GatingDtos.GatingBatchRunRequest;
import io.queryforge.backend.admin.console.gating.dto.GatingDtos.GatingRunConfig;
import io.queryforge.backend.admin.console.gating.dto.GatingDtos.GatingThresholdConfig;
import io.queryforge.backend.admin.console.gating.repository.GatingRepository;
import io.queryforge.backend.admin.console.gating.service.GatingService;
import io.queryforge.backend.admin.console.jobs.dto.LlmJobDtos.LlmJobRow;
import io.queryforge.backend.admin.console.jobs.model.ApprovedLlmJob;
import io.queryforge.backend.admin.console.jobs.repository.LlmJobRepository;
import io.queryforge.backend.admin.console.jobs.service.LlmJobService;
import io.queryforge.backend.admin.console.runtime.service.AdminRetrieverConfiguration;
import io.queryforge.backend.admin.console.synthetic.dto.SyntheticGenerationDtos.SyntheticBatchRunRequest;
import io.queryforge.backend.admin.console.synthetic.dto.SyntheticGenerationDtos.SyntheticGenerationBatchRow;
import io.queryforge.backend.admin.console.synthetic.repository.SyntheticGenerationRepository;
import io.queryforge.backend.admin.console.synthetic.service.SyntheticGenerationService;
import io.queryforge.backend.admin.corpus.run.dto.CorpusRunDtos.RunSummary;
import io.queryforge.backend.admin.pipeline.execution.dto.PipelineExecutionDtos.PipelineRunRequest;
import io.queryforge.backend.admin.pipeline.execution.service.PipelineAdminService;
import io.queryforge.backend.agent.analysis.exception.AnalysisException;
import io.queryforge.backend.agent.domainbuild.configuration.DomainBuildProperties;
import io.queryforge.backend.agent.domainbuild.model.BuildApproval;
import io.queryforge.backend.agent.domainbuild.model.BuildPlan;
import io.queryforge.backend.agent.domainbuild.model.BuildPlan.Estimate;
import io.queryforge.backend.agent.domainbuild.model.BuildStep;
import io.queryforge.backend.agent.domainbuild.model.DomainBuild;
import io.queryforge.backend.agent.domainbuild.repository.DomainBuildRepository;
import io.queryforge.backend.rag.runtime.configuration.dto.ChatConfigDtos.ChatRuntimeConfigResponse;
import io.queryforge.backend.rag.runtime.configuration.service.ChatRuntimeConfigService;
import io.queryforge.backend.rag.runtime.readiness.dto.ChatReadinessDtos.ChatDomainReadinessResponse;
import io.queryforge.backend.rag.runtime.readiness.dto.ChatReadinessDtos.DomainChunkEmbeddingStatus;
import io.queryforge.backend.rag.runtime.readiness.repository.ChatReadinessRepository;
import io.queryforge.backend.rag.runtime.readiness.service.ChatReadinessService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.queryforge.backend.agent.domainbuild.model.DomainBuild.BUILDING_MEMORY;
import static io.queryforge.backend.agent.domainbuild.model.DomainBuild.CANCELLED;
import static io.queryforge.backend.agent.domainbuild.model.DomainBuild.COLLECTING;
import static io.queryforge.backend.agent.domainbuild.model.DomainBuild.EXPIRED;
import static io.queryforge.backend.agent.domainbuild.model.DomainBuild.GATING;
import static io.queryforge.backend.agent.domainbuild.model.DomainBuild.GENERATING;
import static io.queryforge.backend.agent.domainbuild.model.DomainBuild.READY;
import static io.queryforge.backend.agent.domainbuild.model.DomainBuild.REGISTERED;
import static io.queryforge.backend.agent.domainbuild.model.DomainBuild.WAITING_APPROVAL;

/** Looks at the step a build is in and starts the next one. The steps themselves are the existing runs and jobs. */
@Slf4j
@Component
@RequiredArgsConstructor
public class DomainBuildRunner {

    static final String CALL_LIMIT_REACHED = "llm_job_call_limit_reached";
    static final String NO_ACCEPTED_QUERIES = "no_accepted_queries";
    private static final String GATING_PRESET = "full_gating";
    private static final int MAX_ERROR_LENGTH = 500;

    private final DomainBuildRepository repository;
    private final DomainBuildPlanner planner;
    private final DomainBuildProperties properties;
    private final PipelineAdminService pipelineService;
    private final SyntheticGenerationService generationService;
    private final SyntheticGenerationRepository generationRepository;
    private final GatingService gatingService;
    private final GatingRepository gatingRepository;
    private final LlmJobService jobService;
    private final LlmJobRepository jobRepository;
    private final ConsoleExperimentConfig experimentConfig;
    private final AdminRetrieverConfiguration retrieverConfiguration;
    private final ChatRuntimeConfigService chatConfigService;
    private final ChatReadinessService readinessService;
    private final ChatReadinessRepository readinessRepository;
    private final PlatformTransactionManager transactionManager;
    private final ObjectMapper objectMapper;

    /** One transaction with the build locked, so an approval or a cancellation cannot come in between. */
    public void advance(UUID buildId) {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        try {
            transaction.executeWithoutResult(status -> repository.lockBuild(buildId).ifPresent(this::advance));
        } catch (TransientDataAccessException | DataAccessResourceFailureException
                 | CannotCreateTransactionException exception) {
            // The next turn tries again.
            throw exception;
        } catch (RuntimeException exception) {
            log.warn("Build could not continue. buildId={}", buildId, exception);
            transaction.executeWithoutResult(status -> repository.lockBuild(buildId)
                    .filter(build -> !build.finished())
                    .ifPresent(build -> repository.markFailed(
                            buildId, build.status(), "step_not_started", shorten(exception.getMessage()))));
        }
    }

    private void advance(DomainBuild build) {
        switch (build.status()) {
            case REGISTERED -> startCollection(build);
            case COLLECTING -> afterCollection(build);
            case WAITING_APPROVAL -> expireApproval(build);
            case GENERATING -> afterJob(build, () -> startGating(build));
            case GATING -> afterJob(build, () -> startMemoryBuild(build));
            case BUILDING_MEMORY -> afterJob(build, () -> finish(build));
            default -> {
            }
        }
    }

    private void startCollection(DomainBuild build) {
        if (allChunksIndexed(build.domainId())) {
            repository.skipStep(build.buildId(), COLLECTING);
            waitForApproval(build);
            return;
        }
        UUID runId;
        try {
            runId = pipelineService.startFullIngest(PipelineRunRequest.builder()
                    .domainId(build.domainId()).createdBy(build.createdBy()).triggerType("manual").build()).runId();
        } catch (IllegalStateException exception) {
            // Only one collection runs at a time. The next turn tries again.
            log.debug("Build waits for another pipeline run. buildId={}", build.buildId());
            return;
        }
        repository.startStep(build.buildId(), COLLECTING, runId, null);
        repository.updateStatus(build.buildId(), COLLECTING);
    }

    private void afterCollection(DomainBuild build) {
        BuildStep step = step(build);
        RunSummary run = pipelineService.getRun(step.pipelineRunId()).run();
        switch (run.runStatus()) {
            case "queued", "running" -> {
            }
            case "success", "warning" -> {
                if (!allChunksIndexed(build.domainId())) {
                    failStep(build, "documents_not_indexed", "수집은 끝났지만 색인된 문서가 없습니다. 실행 이력에서 단계별 결과를 확인하세요.");
                    return;
                }
                ObjectNode result = objectMapper.createObjectNode().put("run_status", run.runStatus());
                DomainChunkEmbeddingStatus index = indexStatus(build.domainId());
                result.put("chunks", index.domainChunkCount());
                // For example "docs:max_pages" when the site has more pages than were allowed.
                result.set("stopped_sources", run.summaryJson().path("collect").path("stopped_sources"));
                repository.finishStep(build.buildId(), COLLECTING, "completed", result, null);
                waitForApproval(build);
            }
            case "cancelled" -> failStep(build, "collection_cancelled", "수집이 취소되었습니다.");
            default -> failStep(build, "collection_failed", lastLine(run.errorMessage()));
        }
    }

    private void waitForApproval(DomainBuild build) {
        planner.savePlan(build.buildId(), build.domainId(), DomainBuildApprovalService.noChange(), null);
        repository.updateStatus(build.buildId(), WAITING_APPROVAL);
    }

    private void expireApproval(DomainBuild build) {
        BuildApproval approval = repository.findLatestApproval(build.buildId()).orElseThrow();
        if (!approval.expiresAt().isAfter(Instant.now())) {
            repository.closePendingApproval(build.buildId(), "expired", null);
            repository.updateStatus(build.buildId(), EXPIRED);
        }
    }

    /** Called with the approval, in its transaction. */
    void startGeneration(DomainBuild build, BuildPlan plan, String administrator) {
        Map<String, Object> config = llmConfig(plan);
        config.put("chunk_ids", plan.chunkIds());
        config.put("queries_per_chunk", plan.queriesPerChunk());
        config.put("max_total_queries", plan.queries());
        // Saves after each chunk, so an interrupted job repeats at most one.
        config.put("llm_batch_size", 1);
        config.put("llm_summary_max_output_tokens", properties.summary().max());
        config.put("llm_query_max_output_tokens", properties.query().max());
        SyntheticGenerationBatchRow batch = generationService.runApprovedGeneration(
                new SyntheticBatchRunRequest(plan.strategy(), build.domainId(), "build-" + build.buildId(), null, null, null,
                        null, null, null, null, plan.llmModel(), properties.llmRpm(), null, null, administrator),
                config, approvedJob(plan.generation()));
        repository.updateGenerationBatch(build.buildId(), batch.batchId());
        repository.startStep(build.buildId(), GENERATING, null,
                jobRepository.findJobIdByGenerationBatch(batch.batchId()).orElseThrow());
        repository.updateStatus(build.buildId(), GENERATING);
    }

    private void startGating(DomainBuild build) {
        generationRepository.assignQueryDomain(build.generationBatchId(), build.domainId());
        BuildPlan plan = repository.findLatestApproval(build.buildId()).orElseThrow().plan();
        Map<String, Object> config = llmConfig(plan);
        config.put("utility_chunk_scope", "domain");
        // The approved cost covers LLM calls only.
        config.put("cohere_rerank_enabled", false);
        config.put("llm_self_eval_max_output_tokens",
                properties.selfEval().max() * (plan.oneCallPerChunk() ? plan.queriesPerChunk() : 1));
        config.put("rule_short_query_types", properties.shortQueryTypes());
        config.put("self_eval_min_scores", properties.minScores());
        config.put("dedup_scope", "domain");
        config.put("llm_rpm", properties.llmRpm());
        GatingBatchRow batch = gatingService.runApprovedGating(
                new GatingBatchRunRequest(GATING_PRESET, build.domainId(), build.generationBatchId(),
                        List.of(build.generationBatchId()), plan.strategy(), List.of(plan.strategy()), plan.llmModel(),
                        new GatingRunConfig(null, null, null, null, new GatingThresholdConfig(
                                plan.utilityThreshold(), null, null, plan.finalScoreThreshold()), null),
                        build.createdBy()),
                config, approvedJob(plan.gating()));
        repository.updateGatingBatch(build.buildId(), batch.gatingBatchId());
        repository.startStep(build.buildId(), GATING, null,
                jobRepository.findJobIdByGatingBatch(batch.gatingBatchId()).orElseThrow());
        repository.updateStatus(build.buildId(), GATING);
    }

    private void startMemoryBuild(DomainBuild build) {
        gatingRepository.assignResultDomain(build.gatingBatchId(), build.domainId());
        GatingBatchRow gating = gatingRepository.findGatingBatch(build.gatingBatchId()).orElseThrow();
        if (gating.acceptedCount() == 0) {
            repository.markFailed(build.buildId(), GATING, NO_ACCEPTED_QUERIES,
                    "게이팅을 통과한 질의가 없습니다. 기준을 낮춰 새 구축을 시작하면 만든 질의를 다시 씁니다.");
            return;
        }
        BuildPlan plan = repository.findLatestApproval(build.buildId()).orElseThrow().plan();
        String experimentName = "admin_memory_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Map<String, Object> config = experimentConfig.baseExperimentConfig(experimentName, plan.strategy());
        config.put("domain_id", build.domainId().toString());
        config.put("gating_preset", GATING_PRESET);
        config.put("source_generation_strategies", List.of(plan.strategy()));
        config.put("source_gating_batch_id", gating.gatingBatchId().toString());
        config.put("source_gating_run_id", gating.sourceGatingRunId().toString());
        retrieverConfiguration.attachRetrieverConfig(config, retrieverConfiguration.resolveRetrieverConfig(null));
        config.put("retrieval_backend", "db_ann");
        experimentConfig.writeExperimentConfig(experimentName, config);
        repository.startStep(build.buildId(), BUILDING_MEMORY, null,
                jobService.createMemoryBuildJob(experimentName, build.createdBy()));
        repository.updateStatus(build.buildId(), BUILDING_MEMORY);
    }

    /** Checks the new memory with the rules of the chat. The chat settings themselves do not change. */
    private void finish(DomainBuild build) {
        ChatDomainReadinessResponse readiness = readinessService.evaluateReadiness(candidateConfig(build));
        if (readiness.readyForRewrite()) {
            repository.updateStatus(build.buildId(), READY);
        } else {
            repository.markFailed(build.buildId(), BUILDING_MEMORY, "not_ready",
                    shorten("메모리를 만들었지만 재작성에 쓸 수 없습니다: " + String.join("; ", readiness.blockingReasons())));
        }
    }

    private ChatRuntimeConfigResponse candidateConfig(DomainBuild build) {
        ChatRuntimeConfigResponse current = chatConfigService.getConfig(build.domainId());
        GatingBatchRow gating = gatingRepository.findGatingBatch(build.gatingBatchId()).orElseThrow();
        return new ChatRuntimeConfigResponse(
                current.domainId(), current.domainKey(), current.displayName(), current.sourceLanguage(),
                current.enabled(), "selective_rewrite", List.of(gating.methodCode()), gating.gatingPreset(),
                gating.gatingBatchId(), gating.sourceGatingRunId(),
                List.of(gating.gatingBatchId()), List.of(gating.sourceGatingRunId()),
                current.rewriteQueryProfile(), current.rewriteAnchorInjectionEnabled(), current.useSessionContext(),
                current.retrievalBackend(), current.denseEmbeddingModel(), current.retrieverMode(),
                current.retrieverCandidatePoolK(), current.retrieverDenseWeight(), current.retrieverBm25Weight(),
                current.retrieverTechnicalWeight(), current.retrievalTopK(), current.rerankTopN(), current.memoryTopN(),
                current.rewriteCandidateCount(), current.rewriteThreshold(), current.rewriteFailurePolicy(),
                current.routerEnabled(), current.metadata(), current.updatedAt(), current.readyForRewrite(),
                current.readinessMessage());
    }

    private void afterJob(DomainBuild build, Runnable next) {
        BuildStep step = step(build);
        LlmJobRow job = jobService.getJob(step.llmJobId());
        switch (job.jobStatus()) {
            case "completed" -> {
                repository.finishStep(build.buildId(), step.name(), "completed", counts(job.resultJson()), null);
                next.run();
            }
            case "failed" -> failStep(build,
                    job.resultJson().path("failure_category").asText("job_failed"), lastLine(job.errorMessage()));
            case "cancelled" -> {
                repository.finishStep(build.buildId(), step.name(), "cancelled", counts(job.resultJson()), null);
                repository.updateStatus(build.buildId(), CANCELLED);
            }
            default -> {
            }
        }
    }

    /** The job result also holds long lists such as IDs. Only the counts belong to the build. */
    private ObjectNode counts(JsonNode jobResult) {
        ObjectNode counts = objectMapper.createObjectNode();
        for (String name : List.of("generated_queries", "reused_queries", "processed_queries", "accepted_queries",
                "rejected_queries", "memory_entries_built")) {
            JsonNode value = jobResult.findValue(name);
            if (value != null && value.isNumber()) {
                counts.set(name, value);
            }
        }
        return counts;
    }

    private void failStep(DomainBuild build, String errorCode, String errorMessage) {
        repository.finishStep(build.buildId(), build.status(), "failed", objectMapper.createObjectNode(), errorMessage);
        repository.markFailed(build.buildId(), build.status(), errorCode, errorMessage);
    }

    private BuildStep step(DomainBuild build) {
        return repository.findStep(build.buildId(), build.status())
                .orElseThrow(() -> new IllegalStateException("build step is missing: " + build.status()));
    }

    private Map<String, Object> llmConfig(BuildPlan plan) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("llm_provider", plan.llmProvider());
        // Another model would have a price that nobody approved.
        config.put("llm_fallback_models", plan.llmModel());
        if (plan.oneCallPerChunk()) {
            config.put("llm_call_unit", plan.llmCallUnit());
        }
        return config;
    }

    private ApprovedLlmJob approvedJob(Estimate estimate) {
        return new ApprovedLlmJob(estimate.maxCalls(), properties.maxRetries());
    }

    private boolean allChunksIndexed(UUID domainId) {
        DomainChunkEmbeddingStatus status = indexStatus(domainId);
        return status.domainChunkCount() > 0 && status.materializedChunkCount() == status.domainChunkCount();
    }

    private DomainChunkEmbeddingStatus indexStatus(UUID domainId) {
        return readinessRepository.findDomainChunkEmbeddingStatus(
                domainId, chatConfigService.getConfig(domainId).denseEmbeddingModel());
    }

    /** Pipeline errors are Python tracebacks, which name the cause on the last line. */
    private static String lastLine(String message) {
        String text = message == null ? "" : message.trim();
        return text.isEmpty() ? "원인이 기록되지 않았습니다." : shorten(text.substring(text.lastIndexOf('\n') + 1).trim());
    }

    private static String shorten(String message) {
        String text = message == null || message.isBlank() ? "원인이 기록되지 않았습니다." : message;
        return text.length() <= MAX_ERROR_LENGTH ? text : text.substring(0, MAX_ERROR_LENGTH) + "…";
    }
}
