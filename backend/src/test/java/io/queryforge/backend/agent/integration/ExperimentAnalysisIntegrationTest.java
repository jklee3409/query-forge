package io.queryforge.backend.agent.integration;

import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.StoredQueryResult;
import io.queryforge.backend.agent.analysis.repository.ExperimentReadRepository;
import io.queryforge.backend.agent.analysis.service.ExperimentAnalysisService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest
@Testcontainers(disabledWithoutDocker = true)
class ExperimentAnalysisIntegrationTest {

    private static final UUID DATASET = UUID.fromString("00000000-0000-0000-0000-0000000000d1");
    private static final UUID BASE = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID TARGET = UUID.fromString("00000000-0000-0000-0000-000000000002");

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"));

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired
    private NamedParameterJdbcTemplate jdbcTemplate;

    @Autowired
    private ExperimentAnalysisService service;

    @MockitoSpyBean
    private ExperimentReadRepository repository;

    @MockitoBean(name = "llmJobExecutor")
    private ExecutorService executor;

    @BeforeEach
    void storeExperiments() {
        jdbcTemplate.getJdbcTemplate().execute("TRUNCATE rag_test_run, eval_samples, eval_dataset CASCADE");
        update("""
                INSERT INTO eval_dataset (dataset_id, dataset_key, dataset_name) VALUES (:dataset, 'fixture', 'Fixture');
                INSERT INTO eval_samples (sample_id, split, user_query_ko, query_category, expected_chunk_ids)
                VALUES ('q1', 'test', '필터 순서', 'short_user', '["chk-1"]')
                """, Map.of("dataset", DATASET));
        storeRun(BASE, "2026-01-01T00:00:00Z", 0.05);
        storeRun(TARGET, "2026-01-02T00:00:00Z", 0.1);
        // The base row has no stored rank, as in runs recorded before it was added.
        storeResult(BASE, "{\"mode\":\"selective_rewrite\",\"mode_mrr\":0.3333333333333333,\"mode_ndcg\":0.5}");
        storeResult(TARGET, "{\"mode\":\"selective_rewrite\",\"mode_mrr\":0.0,\"mode_ndcg\":0.0,\"final_rank\":null}");
    }

    @Test
    void readsStoredResultsAndComparesThem() {
        StoredQueryResult stored = repository.findQueryResults(BASE).getFirst();
        assertThat(stored.rank()).isEqualTo(3);
        assertThat(stored.expectedChunkIds()).containsExactly("chk-1");
        assertThat(stored.retrievedChunkIds()).containsExactly("chk-9", "chk-1");

        var page = service.listExperiments(null, DATASET, 1);
        assertThat(page.items()).extracting("runId").containsExactly(TARGET);
        assertThat(page.totalCount()).isEqualTo(2);
        assertThat(page.truncated()).isTrue();
        assertThat(service.listExperiments(UUID.randomUUID(), null, 10).items()).isEmpty();

        var comparison = service.compare(BASE, TARGET, null);
        assertThat(comparison.settings().variables()).containsExactly("rewrite_threshold");
        assertThat(comparison.modes().getFirst().regressed()).isEqualTo(1);
        assertThat(service.listRegressedQueries(BASE, TARGET, null, 10).queries().items().getFirst().observations())
                .containsExactly("expected_chunk_missing");
    }

    @Test
    void databaseRejectsWritesInsideTheService() {
        doAnswer(call -> update("UPDATE rag_test_run SET run_label = 'changed'", Map.of()))
                .when(repository).findExperiment(any());

        assertThatThrownBy(() -> service.getExperiment(BASE)).hasMessageContaining("read-only transaction");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM rag_test_run WHERE run_label = 'changed'", Map.of(), Integer.class)).isZero();
    }

    private void storeRun(UUID runId, String createdAt, double threshold) {
        update("""
                INSERT INTO rag_test_run (rag_test_run_id, run_label, status, dataset_id, created_at, metrics_json)
                VALUES (:runId, 'fixture', 'completed', :dataset, CAST(:createdAt AS timestamptz),
                        '{"retrieval":{"summary":[{"mode":"selective_rewrite","ndcg@10":0.5}]}}');
                INSERT INTO rag_test_run_config (rag_test_run_id, config_json)
                VALUES (:runId, jsonb_build_object('snapshot_id', 's1', 'rewrite_threshold', :threshold))
                """, Map.of("runId", runId, "dataset", DATASET, "createdAt", createdAt, "threshold", threshold));
    }

    private void storeResult(UUID runId, String metrics) {
        update("""
                INSERT INTO rag_test_result_detail (
                    rag_test_run_id, sample_id, raw_query, rewrite_query, rewrite_applied, retrieved_chunks, metric_contribution
                ) VALUES (
                    :runId, 'q1', '필터 순서', '필터 순서', FALSE,
                    '[{"chunk_id":"chk-9","score":0.9},{"chunk_id":"chk-1","score":0.8}]', CAST(:metrics AS jsonb)
                )
                """, Map.of("runId", runId, "metrics", metrics));
    }

    private int update(String sql, Map<String, ?> parameters) {
        return jdbcTemplate.update(sql, new MapSqlParameterSource(parameters));
    }
}
