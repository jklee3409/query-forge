package io.queryforge.backend.agent.mcp.tool;

import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.queryforge.backend.agent.domainbuild.dto.DomainBuildDtos.ApprovalView;
import io.queryforge.backend.agent.domainbuild.dto.DomainBuildDtos.BudgetView;
import io.queryforge.backend.agent.domainbuild.dto.DomainBuildDtos.BuildView;
import io.queryforge.backend.agent.domainbuild.dto.DomainBuildDtos.SiteRegistration;
import io.queryforge.backend.agent.domainbuild.model.BuildPlan.Estimate;
import io.queryforge.backend.agent.domainbuild.service.DocumentSiteRegistrationService;
import io.queryforge.backend.agent.domainbuild.service.DomainBuildService;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpTool.McpAnnotations;
import org.springframework.ai.mcp.annotation.McpToolParam;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static io.queryforge.backend.agent.mcp.tool.McpToolResponses.requiredId;

/** Registers a site and runs its build up to the paid steps. No tool here can approve them. */
public class McpBuildTools {

    private static final String CREATED_BY = "mcp";

    private final DocumentSiteRegistrationService sites;
    private final DomainBuildService builds;
    private final McpToolResponses responses;

    public McpBuildTools(DocumentSiteRegistrationService sites, DomainBuildService builds, McpToolResponses responses) {
        this.sites = sites;
        this.builds = builds;
        this.responses = responses;
    }

    @McpTool(
            name = "register_document_site",
            description = """
                    공개된 영어 문서 사이트를 새 도메인으로 등록한다. 문서는 아직 받지 않는다. \
                    사이트의 이용 약관이 자동 수집을 허용하는지 사용자에게 먼저 확인받고, 확인받았을 때만 \
                    collectionPermitted를 true로 넣는다. 스스로 판단해서 넣지 않는다.""",
            annotations = @McpAnnotations(
                    title = "문서 사이트 등록", readOnlyHint = false, destructiveHint = false, idempotentHint = false,
                    openWorldHint = false)
    )
    public CallToolResult registerDocumentSite(
            @McpToolParam(description = "도메인 이름. 영어 소문자, 숫자, 하이픈 2~63자. 예: fastapi") String domainKey,
            @McpToolParam(description = "화면에 보일 이름") String displayName,
            @McpToolParam(description = "수집을 시작할 주소. 예: https://example.com/docs/") String url,
            @McpToolParam(description = "사용자가 이 사이트의 수집이 허용된다고 확인했으면 true") Boolean collectionPermitted,
            @McpToolParam(required = false, description = "수집할 주소의 앞부분. 비우면 시작 주소의 폴더 아래만 받는다")
            List<String> allowPrefixes,
            @McpToolParam(required = false, description = "받을 문서 수. 기본값이자 최대 300") Integer maxPages
    ) {
        return responses.single(() -> sites.register(
                new SiteRegistration(domainKey, displayName, url, allowPrefixes, maxPages, collectionPermitted), CREATED_BY));
    }

    @McpTool(
            name = "start_build",
            description = """
                    도메인의 문서를 수집하고 색인한 뒤, 비용이 드는 질의 생성 앞에서 멈추는 구축을 시작한다. \
                    그다음은 사용자가 approvalUrl의 관리 화면에서 비용을 보고 승인해야 진행된다. \
                    같은 requestKey로 다시 부르면 새로 시작하지 않고 그 구축을 돌려준다. \
                    수집은 문서마다 1초 이상 걸린다. 진행은 get_build_status로 본다.""",
            annotations = @McpAnnotations(
                    title = "구축 시작", readOnlyHint = false, destructiveHint = false, idempotentHint = true,
                    openWorldHint = true)
    )
    public CallToolResult startBuild(
            @McpToolParam(description = "register_document_site나 list_domains에서 받은 도메인 UUID") String domainId,
            @McpToolParam(description = "이 요청을 구분할 이름. 다시 시도할 때 같은 값을 쓴다. 최대 120자") String requestKey
    ) {
        return responses.single(() -> status(
                builds.start(requiredId("domainId", domainId).toString(), requestKey, CREATED_BY)));
    }

    @McpTool(
            name = "get_build_status",
            description = """
                    구축이 어느 단계에 있는지, 예상 호출 수와 비용, 지금까지 쓴 비용, 실패한 이유를 보여 준다. \
                    nextAction에 다음에 할 일이 있다. 수십 초 간격으로만 확인한다.""",
            annotations = @McpAnnotations(
                    title = "구축 상태", readOnlyHint = true, destructiveHint = false, idempotentHint = true,
                    openWorldHint = false)
    )
    public CallToolResult getBuildStatus(@McpToolParam(description = "구축 UUID") String buildId) {
        return responses.single(() -> status(builds.get(requiredId("buildId", buildId))));
    }

    @McpTool(
            name = "cancel_build",
            description = """
                    진행 중인 구축을 멈춘다. 되돌릴 수 없으므로 사용자가 원할 때만 쓴다. \
                    이미 만든 질의와 색인은 남고, 그때까지 쓴 비용은 돌아오지 않는다.""",
            annotations = @McpAnnotations(
                    title = "구축 취소", readOnlyHint = false, destructiveHint = true, idempotentHint = true,
                    openWorldHint = false)
    )
    public CallToolResult cancelBuild(@McpToolParam(description = "구축 UUID") String buildId) {
        return responses.single(() -> status(builds.cancel(requiredId("buildId", buildId))));
    }

    private static BuildStatus status(BuildView build) {
        ApprovalView approval = build.approval();
        return new BuildStatus(
                build.buildId(), build.domainId(), build.status(), nextAction(build),
                build.steps().stream().map(step -> new Step(
                        step.name(), step.status(), step.llmCalls(), step.expectedLlmCalls())).toList(),
                approval == null ? null : new Plan(
                        approval.chunkCount(), approval.queryCount(), approval.llmModel(), approval.total(), approval.budget()),
                build.approvalUrl(), build.costUsd(), build.errorCode(), build.errorMessage());
    }

    private static String nextAction(BuildView build) {
        return switch (build.status()) {
            case "waiting_approval" -> "사용자가 approvalUrl에서 예상 비용을 확인하고 승인해야 한다. 도구로는 승인할 수 없다.";
            case "expired" -> "승인 기한이 지났다. 사용자가 관리 화면에서 다시 시도를 눌러야 한다.";
            case "failed" -> build.canRetry() ? "사용자가 관리 화면에서 원인을 확인하고 다시 시도할 수 있다."
                    : "이어서 할 수 없다. 원인을 해결한 뒤 새 requestKey로 구축을 시작한다.";
            case "ready" -> "구축이 끝났다. 채팅에 쓰려면 사용자가 관리 화면에서 채팅 설정을 바꿔야 한다.";
            case "cancelled" -> "취소되었다. 다시 하려면 새 requestKey로 구축을 시작한다.";
            default -> "진행 중이다. 잠시 뒤 다시 확인한다.";
        };
    }

    public record BuildStatus(
            UUID buildId, UUID domainId, String status, String nextAction, List<Step> steps, Plan plan,
            String approvalUrl, BigDecimal costUsd, String errorCode, String errorMessage
    ) {
    }

    public record Step(String name, String status, Integer llmCalls, Integer expectedLlmCalls) {
    }

    /** @param estimate an estimate, not a price that was agreed on */
    public record Plan(int chunks, int queries, String llmModel, Estimate estimate, BudgetView budget) {
    }
}
