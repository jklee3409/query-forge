package io.queryforge.backend.agent.domainbuild.controller;

import io.queryforge.backend.agent.domainbuild.dto.DomainBuildDtos.ApproveRequest;
import io.queryforge.backend.agent.domainbuild.dto.DomainBuildDtos.BuildStartRequest;
import io.queryforge.backend.agent.domainbuild.dto.DomainBuildDtos.BuildView;
import io.queryforge.backend.agent.domainbuild.dto.DomainBuildDtos.PlanChangeRequest;
import io.queryforge.backend.agent.domainbuild.service.DomainBuildApprovalService;
import io.queryforge.backend.agent.domainbuild.service.DomainBuildService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/admin")
@RequiredArgsConstructor
public class DomainBuildController {

    private static final int HISTORY_SIZE = 20;

    private final DomainBuildService builds;
    private final DomainBuildApprovalService approvals;

    @GetMapping("/domains/{domainRef}/builds")
    public List<BuildView> listBuilds(@PathVariable String domainRef) {
        return builds.list(domainRef, HISTORY_SIZE);
    }

    @PostMapping("/domains/{domainRef}/builds")
    public BuildView startBuild(
            @PathVariable String domainRef, @RequestBody BuildStartRequest request, Principal administrator
    ) {
        return builds.start(domainRef, request.requestKey(), administrator.getName());
    }

    @GetMapping("/builds/{buildId}")
    public BuildView getBuild(@PathVariable UUID buildId) {
        return builds.get(buildId);
    }

    @PostMapping("/builds/{buildId}/plan")
    public BuildView changePlan(@PathVariable UUID buildId, @RequestBody PlanChangeRequest request) {
        return approvals.changePlan(buildId, request);
    }

    @PostMapping("/builds/{buildId}/approve")
    public BuildView approve(
            @PathVariable UUID buildId, @RequestBody ApproveRequest request, Principal administrator
    ) {
        return approvals.approve(buildId, request.planHash(), administrator.getName());
    }

    @PostMapping("/builds/{buildId}/cancel")
    public BuildView cancel(@PathVariable UUID buildId) {
        return builds.cancel(buildId);
    }

    @PostMapping("/builds/{buildId}/retry")
    public BuildView retry(@PathVariable UUID buildId) {
        return approvals.retry(buildId);
    }
}
