package io.queryforge.backend.agent.domainbuild.service;

import io.queryforge.backend.admin.console.jobs.dto.LlmJobDtos.LlmJobRow;
import io.queryforge.backend.admin.console.jobs.service.LlmJobService;
import io.queryforge.backend.admin.pipeline.execution.service.PipelineAdminService;
import io.queryforge.backend.agent.analysis.exception.AnalysisException;
import io.queryforge.backend.agent.domainbuild.dto.DomainBuildDtos.BuildView;
import io.queryforge.backend.agent.domainbuild.dto.DomainBuildDtos.PlanChangeRequest;
import io.queryforge.backend.agent.domainbuild.model.BuildApproval;
import io.queryforge.backend.agent.domainbuild.model.BuildStep;
import io.queryforge.backend.agent.domainbuild.model.DomainBuild;
import io.queryforge.backend.agent.domainbuild.repository.DomainBuildRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

import static io.queryforge.backend.agent.analysis.exception.AnalysisException.Code.CONFLICT;
import static io.queryforge.backend.agent.analysis.exception.AnalysisException.Code.INVALID_ARGUMENT;
import static io.queryforge.backend.agent.domainbuild.model.DomainBuild.COLLECTING;
import static io.queryforge.backend.agent.domainbuild.model.DomainBuild.EXPIRED;
import static io.queryforge.backend.agent.domainbuild.model.DomainBuild.WAITING_APPROVAL;

/** Decisions that cost money. Only the administrator API uses this service. */
@Service
@RequiredArgsConstructor
public class DomainBuildApprovalService {

    private final DomainBuildRepository repository;
    private final DomainBuildService builds;
    private final DomainBuildPlanner planner;
    private final DomainBuildRunner runner;
    private final PipelineAdminService pipelineService;
    private final LlmJobService jobService;

    @Transactional
    public BuildView changePlan(UUID buildId, PlanChangeRequest change) {
        DomainBuild build = lockWaiting(buildId);
        planner.savePlan(buildId, build.domainId(), change, pendingApproval(buildId).plan());
        return builds.get(buildId);
    }

    /** Starts the paid steps in the same transaction, so an approval can neither be lost nor run twice. */
    @Transactional
    public BuildView approve(UUID buildId, String planHash, String administrator) {
        DomainBuild build = lockWaiting(buildId);
        BuildApproval approval = pendingApproval(buildId);
        if (!approval.expiresAt().isAfter(Instant.now())) {
            throw new AnalysisException(CONFLICT, "승인 기한이 지났습니다. 다시 시도를 눌러 새 내용으로 승인하세요.");
        }
        if (!approval.planHash().equals(planHash)) {
            throw new AnalysisException(CONFLICT, "승인할 내용이 바뀌었습니다. 새로고침한 뒤 다시 확인하세요.");
        }
        repository.closePendingApproval(buildId, "approved", administrator);
        runner.startGeneration(build, approval.plan(), administrator);
        return builds.get(buildId);
    }

    /** Continues with the step that stopped. */
    @Transactional
    public BuildView retry(UUID buildId) {
        DomainBuild build = repository.lockBuild(buildId).orElseThrow(() -> DomainBuildService.buildNotFound(buildId));
        repository.lockDomain(build.domainId());
        if (!builds.canRetry(build)) {
            throw new AnalysisException(CONFLICT, "이어서 할 수 없는 구축입니다. 새 구축을 시작하세요.");
        }
        if (EXPIRED.equals(build.status())) {
            planner.savePlan(buildId, build.domainId(), noChange(),
                    repository.findLatestApproval(buildId).map(BuildApproval::plan).orElse(null));
            repository.updateStatus(buildId, WAITING_APPROVAL);
            return builds.get(buildId);
        }
        BuildStep step = repository.findStep(buildId, build.failedStep()).orElse(null);
        if (step != null && "failed".equals(step.status())) {
            restart(buildId, step);
        }
        // A step that did finish is looked at again, for example when starting the next one had failed.
        repository.updateStatus(buildId, build.failedStep());
        return builds.get(buildId);
    }

    private void restart(UUID buildId, BuildStep step) {
        if (COLLECTING.equals(step.name())) {
            String runStatus = pipelineService.getRun(step.pipelineRunId()).run().runStatus();
            UUID runId = step.pipelineRunId();
            if ("failed".equals(runStatus) || "cancelled".equals(runStatus)) {
                try {
                    runId = pipelineService.retryRun(runId).runId();
                } catch (IllegalStateException exception) {
                    throw new AnalysisException(CONFLICT, "다른 수집이 진행 중입니다. 끝난 뒤 다시 시도하세요.");
                }
            }
            repository.startStep(buildId, step.name(), runId, null);
            return;
        }
        LlmJobRow job = jobService.getJob(step.llmJobId());
        if ("failed".equals(job.jobStatus())) {
            jobService.retryJob(job.jobId());
        }
        repository.startStep(buildId, step.name(), null, job.jobId());
    }

    private DomainBuild lockWaiting(UUID buildId) {
        DomainBuild build = repository.lockBuild(buildId).orElseThrow(() -> DomainBuildService.buildNotFound(buildId));
        if (!WAITING_APPROVAL.equals(build.status())) {
            throw new AnalysisException(CONFLICT, "승인을 기다리는 구축이 아닙니다. status=" + build.status());
        }
        return build;
    }

    private BuildApproval pendingApproval(UUID buildId) {
        return repository.findLatestApproval(buildId)
                .filter(approval -> "pending".equals(approval.status()))
                .orElseThrow(() -> new AnalysisException(INVALID_ARGUMENT, "승인할 내용이 없습니다."));
    }

    static PlanChangeRequest noChange() {
        return new PlanChangeRequest(null, null, null, null, null, null, null);
    }
}
