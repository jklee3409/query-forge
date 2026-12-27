package io.queryforge.backend.agent.mcp.tool;

import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.ExperimentComparisonResult;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.RegressedQueries;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.SettingComparison;
import io.queryforge.backend.agent.analysis.service.ExperimentAnalysisService;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpTool.McpAnnotations;
import org.springframework.ai.mcp.annotation.McpToolParam;

import static io.queryforge.backend.agent.mcp.tool.McpToolResponses.limit;
import static io.queryforge.backend.agent.mcp.tool.McpToolResponses.optionalId;
import static io.queryforge.backend.agent.mcp.tool.McpToolResponses.requiredId;

public class McpExperimentTools {

    private final ExperimentAnalysisService service;
    private final McpToolResponses responses;

    public McpExperimentTools(ExperimentAnalysisService service, McpToolResponses responses) {
        this.service = service;
        this.responses = responses;
    }

    @McpTool(
            name = "list_experiments",
            description = """
                    저장된 RAG 실험을 최신순으로 보여 준다. 실험 ID, 데이터셋, 스냅샷, 모드별 점수가 들어 있다. \
                    실험 ID, domainId, datasetId를 모를 때 먼저 쓴다. rewriteValidity가 degraded이면 재작성 실패가 섞인 실험이고 \
                    unknown이면 실패 여부가 기록되지 않은 실험이다.""",
            annotations = @McpAnnotations(
                    title = "실험 목록", readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false)
    )
    public CallToolResult listExperiments(
            @McpToolParam(required = false, description = "도메인 UUID. 생략하면 전체") String domainId,
            @McpToolParam(required = false, description = "평가 데이터셋 UUID. 생략하면 전체") String datasetId,
            @McpToolParam(required = false, description = "가져올 개수. 기본 10, 최대 30. 응답이 길면 더 적게 준다") Integer limit
    ) {
        return responses.paged(
                () -> service.listExperiments(
                        optionalId("domainId", domainId), optionalId("datasetId", datasetId), limit("limit", limit, 10, 30)),
                page -> page,
                (result, page) -> page
        );
    }

    @McpTool(
            name = "get_experiment",
            description = "실험 하나의 핵심 설정, 모드별 점수, 재작성 실패 건수를 보여 준다.",
            annotations = @McpAnnotations(
                    title = "실험 상세", readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false)
    )
    public CallToolResult getExperiment(@McpToolParam(description = "실험 UUID") String runId) {
        return responses.single(() -> service.getExperiment(requiredId("runId", runId)));
    }

    @McpTool(
            name = "compare_experiments",
            description = """
                    같은 데이터셋으로 실행한 두 실험을 비교한다. 점수 차이(target - base), 좋아진·나빠진 질의 수, 설정 차이를 서버가 계산한다. \
                    settings.singleVariable이 true일 때만 설정 하나의 효과로 볼 수 있다. null이면 한쪽에만 기록된 설정이 있어 판단할 수 없다. \
                    questionChanged는 문항 ID는 같지만 두 실험의 질문이 달라 비교에서 뺀 개수다. warnings를 함께 전달해야 한다. \
                    데이터셋이 다르거나 질문이 모두 다르면 not_comparable 오류를 준다.""",
            annotations = @McpAnnotations(
                    title = "두 실험 비교", readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false)
    )
    public CallToolResult compareExperiments(
            @McpToolParam(description = "기준 실험 UUID") String baseRunId,
            @McpToolParam(description = "비교할 실험 UUID") String targetRunId,
            @McpToolParam(required = false, description = "검색 모드. 예: raw_only, selective_rewrite. 생략하면 두 실험에 함께 있는 모드 전체") String mode
    ) {
        return responses.paged(
                () -> service.compare(requiredId("baseRunId", baseRunId), requiredId("targetRunId", targetRunId), blankToNull(mode)),
                result -> result.settings().changes(),
                (result, page) -> {
                    SettingComparison settings = result.settings();
                    return new ExperimentComparisonResult(
                            result.base(), result.target(), result.datasetId(), result.datasetName(), result.modes(),
                            new SettingComparison(
                                    settings.singleVariable(), settings.variables(), page, settings.recordedInOneRunOnly()),
                            result.warnings()
                    );
                }
        );
    }

    @McpTool(
            name = "list_regressed_queries",
            description = """
                    base보다 target에서 점수가 떨어진 질의를 많이 떨어진 순서로 보여 준다. 순서는 nDCG@10 차이, 같으면 MRR@10 차이로 정한다. \
                    observations는 저장된 값에서 확인한 변화이며 원인을 증명하지 않는다. \
                    rewrite_generation_failed: 재작성 생성 실패, rewrite_hurt: 재작성 결과가 원 질의보다 낮음, \
                    rewrite_not_applied: base와 달리 재작성을 적용하지 않음, raw_retrieval_changed: 원 질의 검색 점수부터 다름, \
                    expected_chunk_missing: 상위 10개에 정답 청크 없음, rank_dropped: 첫 정답 청크의 순위 하락, undetermined: 설명할 값 없음. \
                    expectedChunksMayDiffer가 true이면 실험 뒤에 문항이 바뀌어 expectedChunkIds가 당시 정답과 다를 수 있다. \
                    topChunkIds는 저장된 상위 결과(최대 5개)이고 expectedChunkRank는 상위 10개 안의 순위다.""",
            annotations = @McpAnnotations(
                    title = "나빠진 질의", readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false)
    )
    public CallToolResult listRegressedQueries(
            @McpToolParam(description = "기준 실험 UUID") String baseRunId,
            @McpToolParam(description = "비교할 실험 UUID") String targetRunId,
            @McpToolParam(required = false, description = "검색 모드. 생략하면 두 실험에 함께 있는 재작성 모드를 먼저 고른다") String mode,
            @McpToolParam(required = false, description = "가져올 개수. 기본 10, 최대 20") Integer limit
    ) {
        return responses.paged(
                () -> service.listRegressedQueries(
                        requiredId("baseRunId", baseRunId), requiredId("targetRunId", targetRunId),
                        blankToNull(mode), limit("limit", limit, 10, 20)),
                RegressedQueries::queries,
                (result, page) -> new RegressedQueries(
                        result.baseRunId(), result.targetRunId(), result.mode(), result.questionChanged(), page)
        );
    }

    private String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
