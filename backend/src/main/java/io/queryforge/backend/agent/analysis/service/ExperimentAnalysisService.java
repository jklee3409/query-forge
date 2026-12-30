package io.queryforge.backend.agent.analysis.service;

import com.fasterxml.jackson.databind.JsonNode;
import io.queryforge.backend.admin.console.evaluation.run.service.RewriteValidityCalculator;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.AnalysisWarning;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.ExperimentComparisonResult;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.ExperimentDetail;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.ExperimentReference;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.ExperimentSummary;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.MetricChange;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.ModeComparison;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.ModeScore;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.Page;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.QueryChange;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.QueryOutcome;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.RegressedQueries;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.RewriteModel;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.StoredExperiment;
import io.queryforge.backend.agent.analysis.exception.AnalysisException;
import io.queryforge.backend.agent.analysis.repository.ExperimentReadRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.ToDoubleFunction;

import static io.queryforge.backend.agent.analysis.exception.AnalysisException.Code.INVALID_ARGUMENT;
import static io.queryforge.backend.agent.analysis.exception.AnalysisException.Code.NOT_COMPARABLE;
import static io.queryforge.backend.agent.analysis.exception.AnalysisException.Code.NOT_FOUND;

/** Reads stored experiments and compares two of them. It never starts, changes or deletes a run. */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ExperimentAnalysisService {

    /** When no mode is requested, the most representative one that both runs have is used. */
    private static final List<String> MODE_PRIORITY = List.of(
            "selective_rewrite", "selective_rewrite_with_session", "anchor_aware_rewrite", "raw_only"
    );

    private static final List<String> SETTING_KEYS = List.of(
            "generation_strategy", "gating_preset", "source_gating_batch_id", "source_gating_run_id",
            "stage_cutoff_enabled", "stage_cutoff_level", "retrieval_backend", "retriever_mode",
            "retriever_fusion_weights", "retriever_candidate_pool_k", "dense_embedding_model", "retrieval_top_k",
            "rerank_enabled", "retrieval_modes", "rewrite_query_profile", "rewrite_rule", "rewrite_threshold",
            "rewrite_candidate_count", "memory_top_n", "rewrite_anchor_injection_enabled",
            "multi_source_anchor_expansion_enabled", "use_session_context", "rewrite_failure_policy",
            "llm_rewrite_model", "eval_query_language", "run_discipline", "eval_policy_version"
    );

    private final ExperimentReadRepository repository;

    public Page<ExperimentSummary> listExperiments(UUID domainId, UUID datasetId, int limit) {
        List<ExperimentSummary> items = repository.findExperiments(domainId, datasetId, limit).stream()
                .map(this::summarize)
                .toList();
        int total = repository.countExperiments(domainId, datasetId);
        return new Page<>(items, total, total > items.size());
    }

    public ExperimentDetail getExperiment(UUID runId) {
        StoredExperiment run = require(runId);
        Map<String, JsonNode> settings = new LinkedHashMap<>();
        for (String key : SETTING_KEYS) {
            if (run.config().hasNonNull(key)) {
                settings.put(key, run.config().get(key));
            }
        }
        return new ExperimentDetail(
                summarize(run),
                settings,
                text(run.config(), "experiment_key"),
                text(run.metrics().path("retrieval"), "experiment_run_id")
        );
    }

    /** Compares one mode, or every mode the runs share when {@code mode} is null. */
    public ExperimentComparisonResult compare(UUID baseRunId, UUID targetRunId, String mode) {
        Pair pair = load(baseRunId, targetRunId);
        List<String> modes = mode == null ? pair.results().commonModes() : List.of(requireMode(pair, mode));
        requireSameQuestions(pair, modes);
        List<ModeComparison> comparisons = modes.stream().map(name -> compareMode(pair, name)).toList();
        ExperimentReference base = reference(pair.base(), pair.results().baseRewriteModels(modes));
        ExperimentReference target = reference(pair.target(), pair.results().targetRewriteModels(modes));
        List<AnalysisWarning> warnings = warnings(pair, comparisons);
        addQuestionWarnings(warnings, pair, modes);
        addRewriteModelWarnings(warnings, base, target, modes);
        return new ExperimentComparisonResult(
                base,
                target,
                pair.base().datasetId(),
                pair.base().datasetName(),
                comparisons,
                SettingComparator.compare(pair.base().config(), pair.target().config()),
                warnings
        );
    }

    public RegressedQueries listRegressedQueries(UUID baseRunId, UUID targetRunId, String mode, int limit) {
        Pair pair = load(baseRunId, targetRunId);
        String selected = mode == null ? defaultMode(pair) : requireMode(pair, mode);
        requireSameQuestions(pair, List.of(selected));
        List<QueryChange> regressed = pair.results().changes(selected).stream()
                .filter(change -> QueryResultComparator.direction(change) < 0)
                .sorted(QueryResultComparator.WORST_FIRST)
                .toList();
        List<QueryChange> items = regressed.stream().limit(limit).toList();
        return new RegressedQueries(
                baseRunId, targetRunId, selected, pair.results().questionChanged(selected).size(),
                new Page<>(items, regressed.size(), regressed.size() > items.size())
        );
    }

    private Pair load(UUID baseRunId, UUID targetRunId) {
        if (baseRunId.equals(targetRunId)) {
            throw new AnalysisException(INVALID_ARGUMENT, "서로 다른 실험 두 개를 지정해야 합니다.");
        }
        StoredExperiment base = require(baseRunId);
        StoredExperiment target = require(targetRunId);
        if (base.datasetId() == null || !base.datasetId().equals(target.datasetId())) {
            throw new AnalysisException(NOT_COMPARABLE, "평가 데이터셋이 다른 실험은 비교할 수 없습니다. base: "
                    + datasetLabel(base) + ", target: " + datasetLabel(target));
        }
        for (StoredExperiment run : List.of(base, target)) {
            if (!"completed".equals(run.status())) {
                throw new AnalysisException(NOT_COMPARABLE,
                        "완료되지 않은 실험은 비교할 수 없습니다. " + run.runId() + " 상태: " + run.status());
            }
        }
        QueryResultComparator results = new QueryResultComparator(
                repository.findQueryResults(baseRunId), repository.findQueryResults(targetRunId));
        if (results.commonModes().isEmpty()) {
            throw new AnalysisException(NOT_COMPARABLE, "두 실험에 함께 있는 검색 모드의 질의별 결과가 없습니다.");
        }
        return new Pair(base, target, results);
    }

    private StoredExperiment require(UUID runId) {
        return repository.findExperiment(runId)
                .orElseThrow(() -> new AnalysisException(NOT_FOUND, "실험을 찾을 수 없습니다: " + runId));
    }

    private String requireMode(Pair pair, String mode) {
        List<String> modes = pair.results().commonModes();
        if (!modes.contains(mode)) {
            throw new AnalysisException(INVALID_ARGUMENT, "두 실험에 함께 있는 모드만 고를 수 있습니다: " + String.join(", ", modes));
        }
        return mode;
    }

    /** A sample ID can be reused for another question, so sharing a dataset does not mean sharing questions. */
    private void requireSameQuestions(Pair pair, List<String> modes) {
        boolean changed = modes.stream().anyMatch(mode -> !pair.results().questionChanged(mode).isEmpty());
        if (changed && modes.stream().allMatch(mode -> pair.results().changes(mode).isEmpty())) {
            throw new AnalysisException(NOT_COMPARABLE,
                    "데이터셋은 같지만 두 실험이 실행될 때의 질문이 모두 달라 비교할 수 없습니다.");
        }
    }

    private String defaultMode(Pair pair) {
        List<String> modes = pair.results().commonModes();
        return MODE_PRIORITY.stream().filter(modes::contains).findFirst().orElse(modes.getFirst());
    }

    private ModeComparison compareMode(Pair pair, String mode) {
        List<QueryChange> changes = pair.results().changes(mode);
        int improved = (int) changes.stream().filter(change -> QueryResultComparator.direction(change) > 0).count();
        int regressed = (int) changes.stream().filter(change -> QueryResultComparator.direction(change) < 0).count();
        int onlyInBase = pair.results().onlyInBase(mode);
        int onlyInTarget = pair.results().onlyInTarget(mode);
        int questionChanged = pair.results().questionChanged(mode).size();

        List<MetricChange> metrics = new ArrayList<>();
        metrics.add(average("ndcg@10", changes, QueryOutcome::ndcgAt10));
        metrics.add(average("mrr@10", changes, QueryOutcome::mrrAt10));
        // Recall and Hit are stored only as run averages, which match when both runs cover the same queries.
        if (onlyInBase == 0 && onlyInTarget == 0 && questionChanged == 0) {
            JsonNode base = summaryRow(pair.base(), mode);
            JsonNode target = summaryRow(pair.target(), mode);
            metrics.add(change("recall@5", number(base, "recall@5"), number(target, "recall@5")));
            metrics.add(change("hit@5", number(base, "hit@5"), number(target, "hit@5")));
        }
        return new ModeComparison(
                mode, changes.size(), onlyInBase, onlyInTarget, questionChanged,
                improved, regressed, changes.size() - improved - regressed, metrics
        );
    }

    private MetricChange average(String metric, List<QueryChange> changes, ToDoubleFunction<QueryOutcome> value) {
        if (changes.isEmpty()) {
            return new MetricChange(metric, null, null, null);
        }
        return change(
                metric,
                changes.stream().map(QueryChange::base).mapToDouble(value).average().orElseThrow(),
                changes.stream().map(QueryChange::target).mapToDouble(value).average().orElseThrow()
        );
    }

    private MetricChange change(String metric, Double base, Double target) {
        return new MetricChange(metric, base, target, base == null || target == null ? null : target - base);
    }

    private List<AnalysisWarning> warnings(Pair pair, List<ModeComparison> comparisons) {
        List<AnalysisWarning> warnings = new ArrayList<>();
        if (!Objects.equals(snapshotId(pair.base()), snapshotId(pair.target()))) {
            warnings.add(new AnalysisWarning("snapshot_differs", "두 실험이 쓴 메모리 스냅샷이 다릅니다."));
        }
        String baseValidity = validity(pair.base());
        String targetValidity = validity(pair.target());
        if ("degraded".equals(baseValidity) || "degraded".equals(targetValidity)) {
            warnings.add(new AnalysisWarning("rewrite_degraded",
                    "재작성 호출에 실패한 질의가 섞인 실험이 있습니다. base: " + baseValidity + ", target: " + targetValidity));
        }
        if ("unknown".equals(baseValidity) || "unknown".equals(targetValidity)) {
            warnings.add(new AnalysisWarning("rewrite_validity_unknown",
                    "재작성 호출의 실패 여부가 기록되지 않은 실험이 있습니다. base: " + baseValidity + ", target: " + targetValidity));
        }
        if (comparisons.stream().anyMatch(mode -> mode.onlyInBase() > 0 || mode.onlyInTarget() > 0)) {
            warnings.add(new AnalysisWarning("queries_differ", "한쪽 실험에만 있는 질의는 비교에서 뺐습니다."));
        }
        if (pair.base().config().isEmpty() || pair.target().config().isEmpty()) {
            warnings.add(new AnalysisWarning("settings_missing", "설정이 기록되지 않은 실험이 있어 설정 차이를 알 수 없습니다."));
        }
        return warnings;
    }

    private void addQuestionWarnings(List<AnalysisWarning> warnings, Pair pair, List<String> modes) {
        long changed = modes.stream().flatMap(mode -> pair.results().questionChanged(mode).stream()).distinct().count();
        if (changed > 0) {
            warnings.add(new AnalysisWarning("question_changed",
                    "같은 문항 ID지만 두 실험의 질문이 달라 비교에서 뺀 질의가 " + changed + "개 있습니다."));
        }
        long replaced = modes.stream()
                .flatMap(mode -> pair.results().changes(mode).stream())
                .filter(QueryChange::expectedChunksMayDiffer)
                .map(QueryChange::sampleId)
                .distinct()
                .count();
        if (replaced > 0) {
            warnings.add(new AnalysisWarning("expected_chunks_may_differ",
                    "실험 뒤에 문항의 질문이 바뀐 질의가 " + replaced
                            + "개 있습니다. 정답 청크는 현재 문항의 값이라 당시와 다를 수 있습니다."));
        }
    }

    private void addRewriteModelWarnings(
            List<AnalysisWarning> warnings,
            ExperimentReference base,
            ExperimentReference target,
            List<String> modes
    ) {
        if (List.of("raw_only").equals(modes)) {
            return;
        }
        if (base.rewriteModels().isEmpty() || target.rewriteModels().isEmpty()) {
            warnings.add(new AnalysisWarning("rewrite_model_unknown",
                    "실제로 호출한 재작성 모델과 전송 경로가 기록되지 않은 실험이 있습니다."));
        } else if (!base.rewriteModels().equals(target.rewriteModels())) {
            warnings.add(new AnalysisWarning("rewrite_model_differs", "실제로 호출한 재작성 모델이나 전송 경로가 다릅니다."));
        }
    }

    private ExperimentSummary summarize(StoredExperiment run) {
        List<ModeScore> scores = new ArrayList<>();
        for (JsonNode row : run.metrics().path("retrieval").path("summary")) {
            scores.add(new ModeScore(
                    row.path("mode").asText(""),
                    number(row, "recall@5"),
                    number(row, "hit@5"),
                    number(row, "mrr@10"),
                    number(row, "ndcg@10"),
                    number(row, "adoption_rate")
            ));
        }
        return new ExperimentSummary(
                run.runId(), run.label(), run.status(), run.domainId(), run.datasetId(), run.datasetName(),
                run.generationStrategies(), run.gatingPreset(), snapshotId(run), run.createdAt(), run.finishedAt(),
                RewriteValidityCalculator.calculate(run.metrics()), scores
        );
    }

    private ExperimentReference reference(StoredExperiment run, List<RewriteModel> rewriteModels) {
        return new ExperimentReference(run.runId(), run.label(), snapshotId(run), validity(run), rewriteModels);
    }

    private String validity(StoredExperiment run) {
        return RewriteValidityCalculator.calculate(run.metrics()).status();
    }

    private String snapshotId(StoredExperiment run) {
        String snapshotId = text(run.config(), "snapshot_id");
        return snapshotId != null ? snapshotId : text(run.config(), "source_gating_batch_id");
    }

    private String datasetLabel(StoredExperiment run) {
        return run.datasetName() == null ? "기록 없음" : run.datasetName();
    }

    private JsonNode summaryRow(StoredExperiment run, String mode) {
        for (JsonNode row : run.metrics().path("retrieval").path("summary")) {
            if (mode.equals(row.path("mode").asText(""))) {
                return row;
            }
        }
        return run.metrics().path("missing");
    }

    private Double number(JsonNode node, String field) {
        return node.path(field).isNumber() ? node.path(field).doubleValue() : null;
    }

    private String text(JsonNode node, String field) {
        String value = node.path(field).asText("").trim();
        return value.isEmpty() || "null".equals(value) ? null : value;
    }

    private record Pair(StoredExperiment base, StoredExperiment target, QueryResultComparator results) {
    }
}
