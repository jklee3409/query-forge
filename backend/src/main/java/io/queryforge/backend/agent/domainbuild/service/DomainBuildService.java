package io.queryforge.backend.agent.domainbuild.service;

import io.queryforge.backend.admin.console.jobs.service.LlmJobService;
import io.queryforge.backend.admin.domain.identity.dto.DomainIdentityDtos.DomainSummary;
import io.queryforge.backend.admin.domain.identity.service.DomainIdentityService;
import io.queryforge.backend.admin.domain.source.dto.DomainSourceDtos.DomainSource;
import io.queryforge.backend.admin.domain.source.service.DomainSourceService;
import io.queryforge.backend.admin.pipeline.execution.service.PipelineAdminService;
import io.queryforge.backend.admin.pipeline.source.service.SourceCatalogService;
import io.queryforge.backend.agent.analysis.exception.AnalysisException;
import io.queryforge.backend.agent.domainbuild.configuration.DomainBuildProperties;
import io.queryforge.backend.agent.domainbuild.dto.DomainBuildDtos.ApprovalView;
import io.queryforge.backend.agent.domainbuild.dto.DomainBuildDtos.BudgetView;
import io.queryforge.backend.agent.domainbuild.dto.DomainBuildDtos.BuildView;
import io.queryforge.backend.agent.domainbuild.dto.DomainBuildDtos.PreviousBuildView;
import io.queryforge.backend.agent.domainbuild.dto.DomainBuildDtos.RunStepView;
import io.queryforge.backend.agent.domainbuild.dto.DomainBuildDtos.StepView;
import io.queryforge.backend.agent.domainbuild.model.BuildApproval;
import io.queryforge.backend.agent.domainbuild.model.BuildPlan;
import io.queryforge.backend.agent.domainbuild.model.BuildPlan.Estimate;
import io.queryforge.backend.agent.domainbuild.model.BuildStep;
import io.queryforge.backend.agent.domainbuild.model.DomainBuild;
import io.queryforge.backend.agent.domainbuild.repository.DomainBuildRepository;
import io.queryforge.backend.agent.domainbuild.repository.DomainBuildRepository.JobUsage;
import io.queryforge.backend.rag.provider.usage.service.LlmUsageService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static io.queryforge.backend.agent.analysis.exception.AnalysisException.Code.CONFLICT;
import static io.queryforge.backend.agent.analysis.exception.AnalysisException.Code.INVALID_ARGUMENT;
import static io.queryforge.backend.agent.analysis.exception.AnalysisException.Code.NOT_FOUND;
import static io.queryforge.backend.agent.domainbuild.model.DomainBuild.CANCELLED;
import static io.queryforge.backend.agent.domainbuild.model.DomainBuild.EXPIRED;
import static io.queryforge.backend.agent.domainbuild.model.DomainBuild.FAILED;
import static io.queryforge.backend.agent.domainbuild.model.DomainBuild.GATING;
import static io.queryforge.backend.agent.domainbuild.model.DomainBuild.GENERATING;
import static io.queryforge.backend.agent.domainbuild.model.DomainBuild.WAITING_APPROVAL;

/**
 * Starts, shows and cancels a build. MCP tools use this service, so it must not lead to
 * {@link DomainBuildApprovalService}: approving a paid step needs a logged-in administrator.
 */
@Service
@RequiredArgsConstructor
public class DomainBuildService {

    /** Another attempt would end the same way. The user starts a new build instead. */
    private static final Set<String> NOT_RETRYABLE = Set.of(
            DomainBuildRunner.CALL_LIMIT_REACHED, DomainBuildRunner.NO_ACCEPTED_QUERIES);
    private static final int MAX_REQUEST_KEY_LENGTH = 120;

    private final DomainBuildRepository repository;
    private final DomainBuildPlanner planner;
    private final DomainBuildProperties properties;
    private final DomainIdentityService domainService;
    private final DomainSourceService sourceService;
    private final SourceCatalogService sourceCatalog;
    private final PipelineAdminService pipelineService;
    private final LlmJobService jobService;
    private final LlmUsageService usageService;

    /** Collects at once. The paid steps wait for an approval. */
    @Transactional
    public BuildView start(String domainRef, String requestKey, String createdBy) {
        if (requestKey == null || requestKey.isBlank() || requestKey.length() > MAX_REQUEST_KEY_LENGTH) {
            throw new AnalysisException(INVALID_ARGUMENT, "requestKey는 1자 이상 120자 이하여야 합니다.");
        }
        DomainSummary domain = domain(domainRef);
        repository.lockDomain(domain.domainId());
        Optional<DomainBuild> sameRequest = repository.findByRequestKey(domain.domainId(), requestKey.trim());
        if (sameRequest.isPresent()) {
            return view(sameRequest.get());
        }
        requireBuildable(domain);
        repository.findActive(domain.domainId()).ifPresent(active -> {
            throw new AnalysisException(CONFLICT, "이 도메인의 구축이 이미 진행 중입니다. buildId=" + active.buildId());
        });
        return get(repository.insertBuild(domain.domainId(), requestKey.trim(), createdBy));
    }

    @Transactional(readOnly = true)
    public BuildView get(UUID buildId) {
        return view(repository.findBuild(buildId).orElseThrow(() -> buildNotFound(buildId)));
    }

    @Transactional(readOnly = true)
    public List<BuildView> list(String domainRef, int limit) {
        return repository.findBuilds(domain(domainRef).domainId(), limit).stream().map(this::view).toList();
    }

    /** Queries that were already paid for stay, and the next build of the domain reuses them. */
    @Transactional
    public BuildView cancel(UUID buildId) {
        DomainBuild build = repository.lockBuild(buildId).orElseThrow(() -> buildNotFound(buildId));
        if (CANCELLED.equals(build.status())) {
            return view(build);
        }
        if (build.finished()) {
            throw new AnalysisException(CONFLICT, "이미 끝난 구축은 취소할 수 없습니다. status=" + build.status());
        }
        repository.findStep(buildId, build.status()).filter(step -> "running".equals(step.status())).ifPresent(step -> {
            if (step.pipelineRunId() != null) {
                pipelineService.cancelRun(step.pipelineRunId());
            }
            if (step.llmJobId() != null) {
                jobService.cancelJob(step.llmJobId());
            }
            repository.finishStep(buildId, step.name(), "cancelled", step.result(), null);
        });
        repository.closePendingApproval(buildId, "cancelled", null);
        repository.updateStatus(buildId, CANCELLED);
        return get(buildId);
    }

    private DomainSummary domain(String domainRef) {
        try {
            return domainService.resolveDomain(domainRef);
        } catch (IllegalArgumentException exception) {
            throw new AnalysisException(NOT_FOUND, "도메인을 찾을 수 없습니다: " + domainRef);
        }
    }

    private void requireBuildable(DomainSummary domain) {
        if (!"active".equals(domain.status())) {
            throw new AnalysisException(INVALID_ARGUMENT, "보관된 도메인은 구축할 수 없습니다.");
        }
        if (!"en".equals(domain.sourceLanguage()) || !"ko".equals(domain.primaryLanguage())) {
            throw new AnalysisException(INVALID_ARGUMENT, "지금은 영어 문서에 한국어로 질문하는 도메인만 구축할 수 있습니다.");
        }
        List<String> sourceIds = sourceService.findSources(domain.domainId()).stream()
                .filter(DomainSource::active).map(DomainSource::sourceId).toList();
        if (!sourceCatalog.areRegisteredSites(sourceIds)) {
            throw new AnalysisException(INVALID_ARGUMENT,
                    "직접 등록한 문서 사이트만 있는 도메인을 구축할 수 있습니다. 연구용 문서가 있거나 등록한 사이트가 없습니다.");
        }
    }

    private BuildView view(DomainBuild build) {
        BuildApproval approval = repository.findLatestApproval(build.buildId()).orElse(null);
        List<StepView> steps = repository.findSteps(build.buildId()).stream()
                .map(step -> stepView(step, approval == null ? null : approval.plan())).toList();
        BigDecimal cost = steps.stream().map(StepView::costUsd).filter(value -> value != null)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        boolean waiting = WAITING_APPROVAL.equals(build.status());
        return new BuildView(
                build.buildId(), build.domainId(), build.status(), build.failedStep(), build.errorCode(),
                build.errorMessage(), !build.finished(), canRetry(build), steps,
                approval == null ? null : approvalView(build, approval, waiting),
                cost,
                waiting ? properties.adminBaseUrl() + "/admin/domains/" + build.domainId() + "/build" : null,
                build.createdBy(), build.createdAt(), build.updatedAt(), build.finishedAt());
    }

    boolean canRetry(DomainBuild build) {
        boolean stopped = EXPIRED.equals(build.status())
                || FAILED.equals(build.status()) && !NOT_RETRYABLE.contains(String.valueOf(build.errorCode()));
        return stopped && repository.findBuilds(build.domainId(), 1).getFirst().buildId().equals(build.buildId());
    }

    private StepView stepView(BuildStep step, BuildPlan plan) {
        List<RunStepView> progress = step.pipelineRunId() == null ? List.of()
                : pipelineService.getRunSteps(step.pipelineRunId()).stream()
                .map(run -> new RunStepView(run.stepName(), run.stepStatus())).toList();
        Estimate estimate = plan == null ? null
                : GENERATING.equals(step.name()) ? plan.generation()
                : GATING.equals(step.name()) ? plan.gating() : null;
        JobUsage usage = estimate == null || step.llmJobId() == null ? null : repository.findJobUsage(step.llmJobId());
        return new StepView(
                step.name(), step.status(), step.pipelineRunId(), step.llmJobId(), progress,
                usage == null ? null : usage.calls(),
                estimate == null ? null : estimate.expectedCalls(),
                estimate == null ? null : estimate.maxCalls(),
                usage == null ? null : usage.costUsd(),
                step.result(), step.errorMessage(), step.startedAt(), step.finishedAt());
    }

    private ApprovalView approvalView(DomainBuild build, BuildApproval approval, boolean waiting) {
        BuildPlan plan = approval.plan();
        Estimate total = new Estimate(
                plan.generation().expectedCalls() + plan.gating().expectedCalls(),
                plan.generation().maxCalls() + plan.gating().maxCalls(),
                plan.generation().expectedCostUsd().add(plan.gating().expectedCostUsd()),
                plan.generation().maxCostUsd().add(plan.gating().maxCostUsd()));
        return new ApprovalView(
                approval.status(), approval.planHash(), approval.expiresAt(), approval.decidedBy(), approval.decidedAt(),
                plan.kind(), plan.strategy(), plan.llmModel(), plan.chunkIds().size(),
                waiting ? planner.maxChunks(build.domainId(), plan.kind()) : plan.chunkIds().size(),
                plan.queriesPerChunk(), properties.maxQueriesPerChunk(), plan.queries(),
                plan.utilityThreshold(), plan.finalScoreThreshold(), plan.generation(), plan.gating(), total,
                waiting ? budget(total.expectedCostUsd()) : null,
                waiting ? previousBuild(build.domainId()) : null);
    }

    private BudgetView budget(BigDecimal expectedCost) {
        return usageService.findDailyBudget().map(budget -> {
            BigDecimal remaining = budget.limitUsd().subtract(budget.usedTodayUsd()).max(BigDecimal.ZERO);
            return new BudgetView(budget.limitUsd(), budget.usedTodayUsd(), remaining,
                    expectedCost.compareTo(remaining) > 0, budget.timezone().getId());
        }).orElse(null);
    }

    private PreviousBuildView previousBuild(UUID domainId) {
        return repository.findLastReady(domainId).map(last -> {
            int generated = 0;
            int accepted = 0;
            BigDecimal cost = BigDecimal.ZERO;
            for (BuildStep step : repository.findSteps(last.buildId())) {
                generated += step.result().path("generated_queries").asInt(0);
                accepted += step.result().path("accepted_queries").asInt(0);
                if (step.llmJobId() != null) {
                    cost = cost.add(repository.findJobUsage(step.llmJobId()).costUsd());
                }
            }
            return new PreviousBuildView(last.buildId(), generated, accepted, cost);
        }).orElse(null);
    }

    static AnalysisException buildNotFound(UUID buildId) {
        return new AnalysisException(NOT_FOUND, "구축을 찾을 수 없습니다: " + buildId);
    }
}
