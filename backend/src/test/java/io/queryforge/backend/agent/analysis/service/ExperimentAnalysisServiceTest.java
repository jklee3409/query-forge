package io.queryforge.backend.agent.analysis.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.AnalysisWarning;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.MetricChange;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.QueryChange;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.RewriteModel;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.StoredExperiment;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.StoredQueryResult;
import io.queryforge.backend.agent.analysis.exception.AnalysisException;
import io.queryforge.backend.agent.analysis.repository.ExperimentReadRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ExperimentAnalysisServiceTest {

    private static final UUID BASE = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID TARGET = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final UUID DATASET = UUID.fromString("00000000-0000-0000-0000-0000000000d1");
    private static final String SELECTIVE = "selective_rewrite";

    private final ObjectMapper mapper = new ObjectMapper();
    private final ExperimentReadRepository repository = mock(ExperimentReadRepository.class);
    private final ExperimentAnalysisService service = new ExperimentAnalysisService(repository);

    @BeforeEach
    void storeRuns() throws Exception {
        store(BASE, "completed", DATASET, "{\"snapshot_id\":\"s1\",\"rewrite_threshold\":0.05}");
        store(TARGET, "completed", DATASET, "{\"snapshot_id\":\"s1\",\"rewrite_threshold\":0.1}");
    }

    @Test
    void countsAndAveragesOnlyQueriesPresentInBothRuns() {
        results(BASE,
                row("q1", SELECTIVE).score(1.0, 1),
                row("q2", SELECTIVE).score(0.5, 3),
                row("q3", SELECTIVE).score(0.0, null),
                row("q4", SELECTIVE).score(0.4, 4),
                row("only-base", SELECTIVE).score(1.0, 1));
        results(TARGET,
                row("q1", SELECTIVE).score(0.5, 3),
                row("q2", SELECTIVE).score(1.0, 1),
                row("q3", SELECTIVE).score(0.0, null),
                row("q4", SELECTIVE).score(0.4, 5));

        var mode = service.compare(BASE, TARGET, null).modes().getFirst();

        assertThat(mode.comparedQueries()).isEqualTo(4);
        assertThat(mode.onlyInBase()).isEqualTo(1);
        assertThat(mode.onlyInTarget()).isZero();
        assertThat(mode.improved()).isEqualTo(1);
        assertThat(mode.regressed()).as("q1 by nDCG, q4 by MRR on an nDCG tie").isEqualTo(2);
        assertThat(mode.unchanged()).isEqualTo(1);
        // nDCG: base (1.0 + 0.5 + 0.0 + 0.4) / 4 = 0.475, target (0.5 + 1.0 + 0.0 + 0.4) / 4 = 0.475
        // MRR: base (1 + 1/3 + 0 + 1/4) / 4, target (1/3 + 1 + 0 + 1/5) / 4, difference -0.05 / 4
        assertThat(mode.metrics()).extracting(MetricChange::metric).containsExactly("ndcg@10", "mrr@10");
        assertThat(mode.metrics().get(0).base()).isCloseTo(0.475, within(1e-9));
        assertThat(mode.metrics().get(0).delta()).isCloseTo(0.0, within(1e-9));
        assertThat(mode.metrics().get(1).delta()).isCloseTo(-0.0125, within(1e-9));
    }

    @Test
    void addsStoredRunAveragesWhenBothRunsCoverTheSameQueries() {
        results(BASE, row("q1", SELECTIVE).score(1.0, 1));
        results(TARGET, row("q1", SELECTIVE).score(1.0, 1));

        var metrics = service.compare(BASE, TARGET, SELECTIVE).modes().getFirst().metrics();

        assertThat(metrics).extracting(MetricChange::metric)
                .containsExactly("ndcg@10", "mrr@10", "recall@5", "hit@5");
        assertThat(metrics.get(2).base()).isEqualTo(0.4);
    }

    @Test
    void leavesOutSamplesWhoseQuestionChangedBetweenTheRuns() {
        results(BASE,
                row("same", SELECTIVE).score(1.0, 1).replacedLater(),
                row("changed", SELECTIVE).score(1.0, 1).asked("old question"),
                row("unknown", SELECTIVE).score(1.0, 1).asked(null));
        results(TARGET,
                row("same", SELECTIVE).score(0.5, 2).replacedLater(),
                row("changed", SELECTIVE).score(0.0, null).asked("new question"),
                row("unknown", SELECTIVE).score(0.0, null).asked(null));

        var comparison = service.compare(BASE, TARGET, null);
        var mode = comparison.modes().getFirst();
        assertThat(mode.comparedQueries()).isEqualTo(1);
        assertThat(mode.questionChanged()).isEqualTo(2);
        assertThat(mode.regressed()).isEqualTo(1);
        assertThat(mode.metrics()).extracting(MetricChange::metric).containsExactly("ndcg@10", "mrr@10");
        assertThat(comparison.warnings())
                .anySatisfy(warning -> {
                    assertThat(warning.code()).isEqualTo("question_changed");
                    assertThat(warning.message()).contains("2개");
                })
                .anySatisfy(warning -> {
                    assertThat(warning.code()).isEqualTo("expected_chunks_may_differ");
                    assertThat(warning.message()).contains("1개");
                });

        var regressed = service.listRegressedQueries(BASE, TARGET, null, 10);
        assertThat(regressed.questionChanged()).isEqualTo(2);
        assertThat(regressed.queries().items()).extracting(QueryChange::sampleId).containsExactly("same");
        assertThat(regressed.queries().items().getFirst().expectedChunksMayDiffer()).isTrue();
    }

    @Test
    void refusesRunsThatShareADatasetButNoQuestion() {
        results(BASE, row("q1", SELECTIVE).score(1.0, 1).asked("old question"));
        results(TARGET, row("q1", SELECTIVE).score(1.0, 1).asked("new question"));

        assertCode(AnalysisException.Code.NOT_COMPARABLE, () -> service.compare(BASE, TARGET, null));
        assertCode(AnalysisException.Code.NOT_COMPARABLE, () -> service.listRegressedQueries(BASE, TARGET, null, 10));
    }

    @Test
    void listsRegressionsFromWorstWithTheFactsBehindThem() {
        results(BASE,
                row("dropped", "raw_only").score(1.0, 1), row("dropped", SELECTIVE).score(1.0, 1),
                row("lost", "raw_only").score(1.0, 1), row("lost", SELECTIVE).score(1.0, 1),
                row("failed", "raw_only").score(0.2, 6), row("failed", SELECTIVE).score(0.9, 1).applied(),
                row("better", "raw_only").score(0.0, null), row("better", SELECTIVE).score(0.0, null));
        results(TARGET,
                row("dropped", "raw_only").score(1.0, 1), row("dropped", SELECTIVE).score(0.6, 2).applied(),
                row("lost", "raw_only").score(0.0, null), row("lost", SELECTIVE).score(0.0, null),
                row("failed", "raw_only").score(0.2, 6), row("failed", SELECTIVE).score(0.2, 6).failed(),
                row("better", "raw_only").score(0.0, null), row("better", SELECTIVE).score(1.0, 1));

        var regressed = service.listRegressedQueries(BASE, TARGET, null, 2);

        assertThat(regressed.mode()).isEqualTo(SELECTIVE);
        assertThat(regressed.queries().totalCount()).isEqualTo(3);
        assertThat(regressed.queries().truncated()).isTrue();
        assertThat(regressed.queries().items()).extracting(QueryChange::sampleId).containsExactly("lost", "failed");
        assertThat(regressed.queries().items().get(0).observations())
                .containsExactly("raw_retrieval_changed", "expected_chunk_missing");
        assertThat(regressed.queries().items().get(1).observations())
                .containsExactly("rewrite_generation_failed", "rewrite_not_applied", "rank_dropped");

        var dropped = service.listRegressedQueries(BASE, TARGET, SELECTIVE, 10).queries().items().get(2);
        assertThat(dropped.observations()).containsExactly("rewrite_hurt", "rank_dropped");
        assertThat(dropped.base().expectedChunkRank()).isEqualTo(1);
        assertThat(dropped.target().expectedChunkRank()).isEqualTo(2);
        assertThat(dropped.expectedChunkIds()).containsExactly("chk-dropped");
    }

    @Test
    void marksARegressionThatStoredValuesDoNotExplain() {
        // A second expected chunk moved down while the first stayed in place.
        results(BASE, row("q1", SELECTIVE).score(1.0, 1));
        results(TARGET, row("q1", SELECTIVE).score(0.8, 1));

        assertThat(service.listRegressedQueries(BASE, TARGET, null, 10).queries().items().getFirst().observations())
                .containsExactly("undetermined");
    }

    @Test
    void warnsAboutSnapshotAndUnknownRewriteValidity() throws Exception {
        store(TARGET, "completed", DATASET, "{\"snapshot_id\":\"s2\"}");
        results(BASE, row("q1", SELECTIVE).score(1.0, 1));
        results(TARGET, row("q1", SELECTIVE).score(1.0, 1));

        assertThat(service.compare(BASE, TARGET, null).warnings()).extracting(AnalysisWarning::code)
                .containsExactly("snapshot_differs", "rewrite_validity_unknown", "rewrite_model_unknown");
    }

    @Test
    void warnsWhenTheCalledModelOrTransportDiffers() {
        var http = new RewriteModel("gemini", "model-a", "http");
        results(BASE, row("q1", SELECTIVE).score(1.0, 1).model(http), row("q2", SELECTIVE).score(1.0, 1).model(http));
        results(TARGET,
                row("q1", SELECTIVE).score(1.0, 1).model(new RewriteModel("gemini", "model-a", "spring_ai")),
                row("q2", SELECTIVE).score(1.0, 1));

        var comparison = service.compare(BASE, TARGET, null);

        assertThat(comparison.base().rewriteModels()).containsExactly(http);
        assertThat(comparison.warnings()).extracting(AnalysisWarning::code).contains("rewrite_model_differs");
    }

    @Test
    void refusesPairsThatCannotBeCompared() throws Exception {
        results(BASE, row("q1", SELECTIVE).score(1.0, 1));
        results(TARGET);
        assertCode(AnalysisException.Code.NOT_COMPARABLE, () -> service.compare(BASE, TARGET, null));

        store(TARGET, "completed", UUID.randomUUID(), "{}");
        assertCode(AnalysisException.Code.NOT_COMPARABLE, () -> service.compare(BASE, TARGET, null));

        store(TARGET, "failed", DATASET, "{}");
        assertCode(AnalysisException.Code.NOT_COMPARABLE, () -> service.listRegressedQueries(BASE, TARGET, null, 10));
    }

    @Test
    void distinguishesUnknownRunsFromInvalidArguments() {
        results(BASE, row("q1", SELECTIVE).score(1.0, 1));
        results(TARGET, row("q1", SELECTIVE).score(1.0, 1));

        assertCode(AnalysisException.Code.NOT_FOUND, () -> service.getExperiment(UUID.randomUUID()));
        assertCode(AnalysisException.Code.INVALID_ARGUMENT, () -> service.compare(BASE, BASE, null));
        assertCode(AnalysisException.Code.INVALID_ARGUMENT, () -> service.compare(BASE, TARGET, "raw_only"));
    }

    private void assertCode(AnalysisException.Code code, org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(AnalysisException.class,
                exception -> assertThat(exception.code()).isEqualTo(code));
    }

    private void store(UUID runId, String status, UUID datasetId, String config) throws Exception {
        JsonNode metrics = mapper.readTree("""
                {"retrieval":{"active_modes":["raw_only","selective_rewrite"],
                 "summary":[{"mode":"selective_rewrite","recall@5":0.4,"hit@5":0.5,"mrr@10":0.3,"ndcg@10":0.35}]}}
                """);
        when(repository.findExperiment(runId)).thenReturn(Optional.of(new StoredExperiment(
                runId, "run", status, null, datasetId, "dataset", mapper.createArrayNode(), "full_gating",
                null, null, mapper.readTree(config), metrics)));
    }

    private void results(UUID runId, Row... rows) {
        when(repository.findQueryResults(runId)).thenReturn(List.of(rows).stream().map(Row::build).toList());
    }

    private static Row row(String sampleId, String mode) {
        return new Row(sampleId, mode);
    }

    private static final class Row {
        private final String sampleId;
        private final String mode;
        private double ndcg;
        private Integer rank;
        private boolean applied;
        private boolean failed;
        private RewriteModel model;
        private String query;
        private boolean current = true;

        private Row(String sampleId, String mode) {
            this.sampleId = sampleId;
            this.query = "query " + sampleId;
            this.mode = mode;
        }

        private Row score(double ndcg, Integer rank) {
            this.ndcg = ndcg;
            this.rank = rank;
            return this;
        }

        private Row applied() {
            this.applied = true;
            return this;
        }

        private Row failed() {
            this.failed = true;
            return this;
        }

        private Row model(RewriteModel model) {
            this.model = model;
            return this;
        }

        private Row asked(String query) {
            this.query = query;
            return this;
        }

        private Row replacedLater() {
            this.current = false;
            return this;
        }

        private StoredQueryResult build() {
            return new StoredQueryResult(sampleId, mode, query, "final " + sampleId, applied, failed,
                    ndcg, rank == null ? 0.0 : 1.0 / rank, rank, null, null, model, current,
                    List.of("chk-" + sampleId), List.of("chk-other"));
        }
    }
}
