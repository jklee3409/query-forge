package io.queryforge.backend.agent.analysis.service;

import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.QueryChange;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.QueryOutcome;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.RewriteModel;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.StoredQueryResult;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** Compares the stored results of two runs query by query within one mode. */
final class QueryResultComparator {

    private static final String RAW_ONLY = "raw_only";
    private static final double TOLERANCE = 1e-9;

    static final Comparator<QueryChange> WORST_FIRST = Comparator
            .comparingDouble(QueryChange::ndcgDelta)
            .thenComparingDouble(QueryChange::mrrDelta)
            .thenComparing(QueryChange::sampleId);

    private final Map<String, Map<String, StoredQueryResult>> base;
    private final Map<String, Map<String, StoredQueryResult>> target;

    QueryResultComparator(List<StoredQueryResult> base, List<StoredQueryResult> target) {
        this.base = byMode(base);
        this.target = byMode(target);
    }

    List<String> commonModes() {
        return base.keySet().stream().filter(target::containsKey).toList();
    }

    int onlyInBase(String mode) {
        return missingFrom(base.get(mode), target.get(mode));
    }

    int onlyInTarget(String mode) {
        return missingFrom(target.get(mode), base.get(mode));
    }

    List<RewriteModel> baseRewriteModels(List<String> modes) {
        return rewriteModels(base, modes);
    }

    List<RewriteModel> targetRewriteModels(List<String> modes) {
        return rewriteModels(target, modes);
    }

    private static List<RewriteModel> rewriteModels(
            Map<String, Map<String, StoredQueryResult>> results,
            List<String> modes
    ) {
        return modes.stream()
                .flatMap(mode -> results.get(mode).values().stream())
                .map(StoredQueryResult::rewriteModel)
                .filter(Objects::nonNull)
                .distinct()
                .sorted(Comparator.comparing(RewriteModel::toString))
                .toList();
    }

    /** Samples present in both runs whose stored questions are not confirmed to be the same. */
    Set<String> questionChanged(String mode) {
        Map<String, StoredQueryResult> targetResults = target.get(mode);
        return base.get(mode).values().stream()
                .filter(before -> targetResults.containsKey(before.sampleId()))
                .filter(before -> !sameQuestion(before, targetResults.get(before.sampleId())))
                .map(StoredQueryResult::sampleId)
                .collect(Collectors.toSet());
    }

    private static boolean sameQuestion(StoredQueryResult before, StoredQueryResult after) {
        return before.query() != null && before.query().equals(after.query());
    }

    /** Samples that asked the same question in both runs, in sample order. */
    List<QueryChange> changes(String mode) {
        Map<String, StoredQueryResult> targetResults = target.get(mode);
        List<QueryChange> changes = new ArrayList<>();
        base.get(mode).forEach((sampleId, before) -> {
            StoredQueryResult after = targetResults.get(sampleId);
            if (after != null && sameQuestion(before, after)) {
                changes.add(new QueryChange(
                        sampleId,
                        after.query(),
                        delta(before.ndcg(), after.ndcg()),
                        delta(before.mrr(), after.mrr()),
                        outcome(before),
                        outcome(after),
                        after.expectedChunkIds(),
                        !after.queryIsCurrent(),
                        direction(before, after) < 0 ? observations(before, after) : List.of()
                ));
            }
        });
        return changes;
    }

    /** Negative when the query got worse. nDCG@10 decides, and MRR@10 breaks a tie. */
    static int direction(QueryChange change) {
        return change.ndcgDelta() != 0.0 ? (int) Math.signum(change.ndcgDelta()) : (int) Math.signum(change.mrrDelta());
    }

    private static int direction(StoredQueryResult before, StoredQueryResult after) {
        double ndcg = delta(before.ndcg(), after.ndcg());
        return ndcg != 0.0 ? (int) Math.signum(ndcg) : (int) Math.signum(delta(before.mrr(), after.mrr()));
    }

    /** Facts read from the stored rows. They describe what changed and do not prove why. */
    private List<String> observations(StoredQueryResult before, StoredQueryResult after) {
        List<String> observations = new ArrayList<>();
        if (after.rewriteFailed()) {
            observations.add("rewrite_generation_failed");
        }
        if (after.rewriteApplied() && worseThanRaw(after)) {
            observations.add("rewrite_hurt");
        }
        if (before.rewriteApplied() && !after.rewriteApplied()) {
            observations.add("rewrite_not_applied");
        }
        if (rawChanged(after.sampleId())) {
            observations.add("raw_retrieval_changed");
        }
        if (!after.expectedChunkIds().isEmpty() && after.rank() == null) {
            observations.add("expected_chunk_missing");
        }
        if (before.rank() != null && after.rank() != null && after.rank() > before.rank()) {
            observations.add("rank_dropped");
        }
        return observations.isEmpty() ? List.of("undetermined") : observations;
    }

    private boolean worseThanRaw(StoredQueryResult result) {
        StoredQueryResult raw = target.getOrDefault(RAW_ONLY, Map.of()).get(result.sampleId());
        Double rawNdcg = raw != null ? Double.valueOf(raw.ndcg()) : result.rawNdcg();
        Double rawMrr = raw != null ? Double.valueOf(raw.mrr()) : result.rawMrr();
        if (rawNdcg == null || rawMrr == null) {
            return false;
        }
        double ndcg = delta(rawNdcg, result.ndcg());
        return ndcg < 0.0 || (ndcg == 0.0 && delta(rawMrr, result.mrr()) < 0.0);
    }

    private boolean rawChanged(String sampleId) {
        StoredQueryResult before = base.getOrDefault(RAW_ONLY, Map.of()).get(sampleId);
        StoredQueryResult after = target.getOrDefault(RAW_ONLY, Map.of()).get(sampleId);
        return before != null && after != null
                && (delta(before.ndcg(), after.ndcg()) != 0.0 || delta(before.mrr(), after.mrr()) != 0.0);
    }

    private static QueryOutcome outcome(StoredQueryResult result) {
        return new QueryOutcome(
                result.finalQuery(), result.rewriteApplied(), result.rank(),
                result.ndcg(), result.mrr(), result.retrievedChunkIds()
        );
    }

    private static double delta(double before, double after) {
        double delta = after - before;
        return Math.abs(delta) < TOLERANCE ? 0.0 : delta;
    }

    private static int missingFrom(Map<String, StoredQueryResult> results, Map<String, StoredQueryResult> other) {
        return (int) results.keySet().stream().filter(sampleId -> !other.containsKey(sampleId)).count();
    }

    private static Map<String, Map<String, StoredQueryResult>> byMode(List<StoredQueryResult> results) {
        Map<String, Map<String, StoredQueryResult>> modes = new LinkedHashMap<>();
        for (StoredQueryResult result : results) {
            modes.computeIfAbsent(result.mode(), ignored -> new LinkedHashMap<>()).put(result.sampleId(), result);
        }
        return modes;
    }
}
