package io.queryforge.backend.admin.console.evaluation.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.queryforge.backend.admin.console.runtime.service.ConsoleEnvironment;
import io.queryforge.backend.common.security.AdminMockMvc;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.ExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AdminMockMvc
@Testcontainers(disabledWithoutDocker = true)
@Sql(
        statements = """
                TRUNCATE TABLE
                    retrieval_results,
                    rerank_results,
                    eval_judgments,
                    online_query_rewrite_log,
                    rag_eval_experiment_record,
                    rag_test_result_detail,
                    rag_test_result_summary,
                    rag_test_run_config,
                    llm_job_item,
                    llm_job,
                    rag_test_run,
                    online_queries,
                    experiment_runs,
                    experiments,
                    eval_samples
                RESTART IDENTITY CASCADE;
                """,
        executionPhase = Sql.ExecutionPhase.BEFORE_TEST_METHOD
)
@Sql(
        statements = """
                TRUNCATE TABLE
                    retrieval_results,
                    rerank_results,
                    eval_judgments,
                    online_query_rewrite_log,
                    rag_eval_experiment_record,
                    rag_test_result_detail,
                    rag_test_result_summary,
                    rag_test_run_config,
                    llm_job_item,
                    llm_job,
                    rag_test_run,
                    online_queries,
                    experiment_runs,
                    experiments,
                    eval_samples
                RESTART IDENTITY CASCADE;
                """,
        executionPhase = Sql.ExecutionPhase.AFTER_TEST_METHOD
)
class AdminConsoleRagIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres")
    )
            .withDatabaseName("query_forge_test")
            .withUsername("query_forge")
            .withPassword("query_forge");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private NamedParameterJdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoSpyBean
    private ConsoleEnvironment consoleEnvironment;

    @MockitoBean(name = "llmJobExecutor")
    private ExecutorService executor;

    @Test
    void deleteRagTestRemovesRunWithRelatedResults() throws Exception {
        UUID runId = UUID.randomUUID();
        UUID retrievalExperimentRunId = UUID.randomUUID();
        UUID answerExperimentRunId = UUID.randomUUID();
        UUID memoryExperimentRunId = UUID.randomUUID();
        UUID unrelatedExperimentRunId = UUID.randomUUID();
        UUID configId = UUID.randomUUID();
        UUID detailId = UUID.randomUUID();
        UUID recordId = UUID.randomUUID();
        UUID onlineQueryId = UUID.randomUUID();
        UUID evalOnlineQueryId = UUID.randomUUID();
        UUID rewriteLogId = UUID.randomUUID();
        UUID llmJobId = UUID.randomUUID();
        UUID llmJobItemId = UUID.randomUUID();
        UUID retrievalResultId = UUID.randomUUID();
        UUID retrievalCascadeResultId = UUID.randomUUID();
        UUID rerankResultId = UUID.randomUUID();
        UUID rerankCascadeResultId = UUID.randomUUID();
        UUID judgmentId = UUID.randomUUID();
        String sampleId = "sample-delete-rag-run";
        String runMetricsJson = String.format(
                "{\"retrieval\":{\"experiment_run_id\":\"%s\"},\"memory\":{\"experiment_run_id\":\"%s\"}}",
                retrievalExperimentRunId,
                memoryExperimentRunId
        );
        String summaryMetricsJson = String.format(
                "{\"answer\":{\"experiment_run_id\":\"%s\"}}",
                answerExperimentRunId
        );
        String jobResultJson = String.format(
                "{\"build-memory\":{\"experiment_run_id\":\"%s\"},\"eval-answer\":{\"experiment_run_id\":\"%s\"}}",
                memoryExperimentRunId,
                answerExperimentRunId
        );

        jdbcTemplate.update(
                """
                INSERT INTO experiment_runs (
                    experiment_run_id,
                    run_label,
                    status,
                    parameters,
                    metrics,
                    started_at,
                    finished_at
                ) VALUES (
                    :experimentRunId,
                    :runLabel,
                    'completed',
                    '{}'::jsonb,
                    '{}'::jsonb,
                    NOW(),
                    NOW()
                )
                """,
                new MapSqlParameterSource()
                        .addValue("experimentRunId", retrievalExperimentRunId)
                        .addValue("runLabel", "retrieval-run")
        );
        jdbcTemplate.update(
                """
                INSERT INTO experiment_runs (
                    experiment_run_id,
                    run_label,
                    status,
                    parameters,
                    metrics,
                    started_at,
                    finished_at
                ) VALUES (
                    :experimentRunId,
                    :runLabel,
                    'completed',
                    '{}'::jsonb,
                    '{}'::jsonb,
                    NOW(),
                    NOW()
                )
                """,
                new MapSqlParameterSource()
                        .addValue("experimentRunId", answerExperimentRunId)
                        .addValue("runLabel", "answer-run")
        );
        jdbcTemplate.update(
                """
                INSERT INTO experiment_runs (
                    experiment_run_id,
                    run_label,
                    status,
                    parameters,
                    metrics,
                    started_at,
                    finished_at
                ) VALUES (
                    :experimentRunId,
                    :runLabel,
                    'completed',
                    '{}'::jsonb,
                    '{}'::jsonb,
                    NOW(),
                    NOW()
                )
                """,
                new MapSqlParameterSource()
                        .addValue("experimentRunId", memoryExperimentRunId)
                        .addValue("runLabel", "memory-run")
        );
        jdbcTemplate.update(
                """
                INSERT INTO experiment_runs (
                    experiment_run_id,
                    run_label,
                    status,
                    parameters,
                    metrics,
                    started_at,
                    finished_at
                ) VALUES (
                    :experimentRunId,
                    :runLabel,
                    'completed',
                    '{}'::jsonb,
                    '{}'::jsonb,
                    NOW(),
                    NOW()
                )
                """,
                new MapSqlParameterSource()
                        .addValue("experimentRunId", unrelatedExperimentRunId)
                        .addValue("runLabel", "unrelated-run")
        );

        jdbcTemplate.update(
                """
                INSERT INTO rag_test_run (
                    rag_test_run_id,
                    status,
                    generation_method_codes,
                    generation_batch_ids,
                    gating_applied,
                    rewrite_enabled,
                    selective_rewrite,
                    use_session_context,
                    source_experiment_run_id,
                    metrics_json,
                    metadata,
                    created_by
                ) VALUES (
                    :runId,
                    'completed',
                    '["A"]'::jsonb,
                    '[]'::jsonb,
                    TRUE,
                    TRUE,
                    TRUE,
                    FALSE,
                    :sourceExperimentRunId,
                    CAST(:metricsJson AS jsonb),
                    '{}'::jsonb,
                    'test-admin'
                )
                """,
                new MapSqlParameterSource()
                        .addValue("runId", runId)
                        .addValue("sourceExperimentRunId", retrievalExperimentRunId)
                        .addValue("metricsJson", runMetricsJson)
        );
        jdbcTemplate.update(
                """
                INSERT INTO rag_test_run_config (
                    config_id,
                    rag_test_run_id,
                    config_json
                ) VALUES (
                    :configId,
                    :runId,
                    '{}'::jsonb
                )
                """,
                new MapSqlParameterSource()
                        .addValue("configId", configId)
                        .addValue("runId", runId)
        );
        jdbcTemplate.update(
                """
                INSERT INTO rag_test_result_summary (
                    rag_test_run_id,
                    recall_at_5,
                    hit_at_5,
                    mrr_at_10,
                    ndcg_at_10,
                    answer_metrics,
                    metrics_json
                ) VALUES (
                    :runId,
                    0.5,
                    1.0,
                    0.7,
                    0.8,
                    '{}'::jsonb,
                    CAST(:metricsJson AS jsonb)
                )
                """,
                new MapSqlParameterSource()
                        .addValue("runId", runId)
                        .addValue("metricsJson", summaryMetricsJson)
        );
        jdbcTemplate.update(
                """
                INSERT INTO rag_test_result_detail (
                    detail_id,
                    rag_test_run_id,
                    query_category,
                    raw_query,
                    rewrite_query,
                    rewrite_applied,
                    memory_candidates,
                    rewrite_candidates,
                    retrieved_chunks,
                    metric_contribution,
                    hit_target
                ) VALUES (
                    :detailId,
                    :runId,
                    'factoid',
                    'raw',
                    'rewrite',
                    TRUE,
                    '[]'::jsonb,
                    '[]'::jsonb,
                    '[]'::jsonb,
                    '{}'::jsonb,
                    TRUE
                )
                """,
                new MapSqlParameterSource()
                        .addValue("detailId", detailId)
                        .addValue("runId", runId)
        );
        jdbcTemplate.update(
                """
                INSERT INTO rag_eval_experiment_record (
                    record_id,
                    rag_test_run_id,
                    snapshot_id,
                    generation_strategy,
                    gating_config,
                    memory_size,
                    retrieval_config,
                    rewrite_config,
                    metrics
                ) VALUES (
                    :recordId,
                    :runId,
                    'snapshot-1',
                    '["A"]'::jsonb,
                    '{}'::jsonb,
                    1,
                    '{}'::jsonb,
                    '{}'::jsonb,
                    '{}'::jsonb
                )
                """,
                new MapSqlParameterSource()
                        .addValue("recordId", recordId)
                        .addValue("runId", runId)
        );
        jdbcTemplate.update(
                """
                INSERT INTO llm_job (
                    job_id,
                    job_type,
                    command_name,
                    rag_test_run_id,
                    command_args,
                    total_items,
                    max_retries,
                    result_json
                ) VALUES (
                    :jobId,
                    'RUN_RAG_TEST',
                    'rag-pipeline',
                    :runId,
                    '{}'::jsonb,
                    3,
                    1,
                    CAST(:resultJson AS jsonb)
                )
                """,
                new MapSqlParameterSource()
                        .addValue("jobId", llmJobId)
                        .addValue("runId", runId)
                        .addValue("resultJson", jobResultJson)
        );
        jdbcTemplate.update(
                """
                INSERT INTO llm_job_item (
                    job_item_id,
                    job_id,
                    item_order,
                    item_type,
                    payload_json
                ) VALUES (
                    :jobItemId,
                    :jobId,
                    1,
                    'build-memory',
                    '{}'::jsonb
                )
                """,
                new MapSqlParameterSource()
                        .addValue("jobItemId", llmJobItemId)
                        .addValue("jobId", llmJobId)
        );
        jdbcTemplate.update(
                """
                INSERT INTO eval_samples (
                    sample_id,
                    split,
                    user_query_ko,
                    query_category
                ) VALUES (
                    :sampleId,
                    'test',
                    'delete verification query',
                    'factoid'
                )
                """,
                new MapSqlParameterSource("sampleId", sampleId)
        );
        jdbcTemplate.update(
                """
                INSERT INTO eval_judgments (
                    judgment_id,
                    sample_id,
                    experiment_run_id,
                    evaluator_type,
                    metrics,
                    notes
                ) VALUES (
                    :judgmentId,
                    :sampleId,
                    :experimentRunId,
                    'rule',
                    '{}'::jsonb,
                    'answer_eval:test'
                )
                """,
                new MapSqlParameterSource()
                        .addValue("judgmentId", judgmentId)
                        .addValue("sampleId", sampleId)
                        .addValue("experimentRunId", answerExperimentRunId)
        );
        jdbcTemplate.update(
                """
                INSERT INTO online_queries (
                    online_query_id,
                    experiment_run_id,
                    raw_query
                ) VALUES (
                    :onlineQueryId,
                    :experimentRunId,
                    'query for experiment cascade'
                )
                """,
                new MapSqlParameterSource()
                        .addValue("onlineQueryId", evalOnlineQueryId)
                        .addValue("experimentRunId", memoryExperimentRunId)
        );
        jdbcTemplate.update(
                """
                INSERT INTO retrieval_results (
                    retrieval_result_id,
                    eval_sample_id,
                    result_scope,
                    rank,
                    retriever_name,
                    score,
                    metadata
                ) VALUES (
                    :resultId,
                    :sampleId,
                    'eval',
                    1,
                    'pgvector',
                    0.77,
                    CAST(:metadataJson AS jsonb)
                )
                """,
                new MapSqlParameterSource()
                        .addValue("resultId", retrievalResultId)
                        .addValue("sampleId", sampleId)
                        .addValue("metadataJson", String.format("{\"experiment_run_id\":\"%s\"}", retrievalExperimentRunId))
        );
        jdbcTemplate.update(
                """
                INSERT INTO retrieval_results (
                    retrieval_result_id,
                    online_query_id,
                    eval_sample_id,
                    result_scope,
                    rank,
                    retriever_name,
                    score,
                    metadata
                ) VALUES (
                    :resultId,
                    :onlineQueryId,
                    :sampleId,
                    'eval',
                    2,
                    'pgvector',
                    0.66,
                    '{}'::jsonb
                )
                """,
                new MapSqlParameterSource()
                        .addValue("resultId", retrievalCascadeResultId)
                        .addValue("onlineQueryId", evalOnlineQueryId)
                        .addValue("sampleId", sampleId)
        );
        jdbcTemplate.update(
                """
                INSERT INTO rerank_results (
                    rerank_result_id,
                    eval_sample_id,
                    rank,
                    model_name,
                    relevance_score,
                    metadata
                ) VALUES (
                    :resultId,
                    :sampleId,
                    1,
                    'cohere-rerank',
                    0.91,
                    CAST(:metadataJson AS jsonb)
                )
                """,
                new MapSqlParameterSource()
                        .addValue("resultId", rerankResultId)
                        .addValue("sampleId", sampleId)
                        .addValue("metadataJson", String.format("{\"experiment_run_id\":\"%s\"}", answerExperimentRunId))
        );
        jdbcTemplate.update(
                """
                INSERT INTO rerank_results (
                    rerank_result_id,
                    online_query_id,
                    eval_sample_id,
                    rank,
                    model_name,
                    relevance_score,
                    metadata
                ) VALUES (
                    :resultId,
                    :onlineQueryId,
                    :sampleId,
                    2,
                    'cohere-rerank',
                    0.83,
                    '{}'::jsonb
                )
                """,
                new MapSqlParameterSource()
                        .addValue("resultId", rerankCascadeResultId)
                        .addValue("onlineQueryId", evalOnlineQueryId)
                        .addValue("sampleId", sampleId)
        );
        jdbcTemplate.update(
                """
                INSERT INTO online_queries (
                    online_query_id,
                    raw_query
                ) VALUES (
                    :onlineQueryId,
                    'raw query for delete test'
                )
                """,
                new MapSqlParameterSource("onlineQueryId", onlineQueryId)
        );
        jdbcTemplate.update(
                """
                INSERT INTO online_query_rewrite_log (
                    rewrite_log_id,
                    online_query_id,
                    run_id,
                    raw_query,
                    generation_method_codes,
                    generation_batch_ids
                ) VALUES (
                    :rewriteLogId,
                    :onlineQueryId,
                    :runId,
                    'raw query for delete test',
                    '["A"]'::jsonb,
                    '[]'::jsonb
                )
                """,
                new MapSqlParameterSource()
                        .addValue("rewriteLogId", rewriteLogId)
                        .addValue("onlineQueryId", onlineQueryId)
                        .addValue("runId", runId)
        );

        mockMvc.perform(delete("/api/admin/console/rag/tests/{runId}", runId))
                .andExpect(status().isOk());

        assertThat(countRows("SELECT COUNT(*) FROM rag_test_run WHERE rag_test_run_id = :runId", runId)).isZero();
        assertThat(countRows("SELECT COUNT(*) FROM rag_test_run_config WHERE rag_test_run_id = :runId", runId)).isZero();
        assertThat(countRows("SELECT COUNT(*) FROM rag_test_result_summary WHERE rag_test_run_id = :runId", runId)).isZero();
        assertThat(countRows("SELECT COUNT(*) FROM rag_test_result_detail WHERE rag_test_run_id = :runId", runId)).isZero();
        assertThat(countRows("SELECT COUNT(*) FROM rag_eval_experiment_record WHERE rag_test_run_id = :runId", runId)).isZero();
        assertThat(countRows("SELECT COUNT(*) FROM online_query_rewrite_log WHERE run_id = :runId", runId)).isZero();
        assertThat(countRows("SELECT COUNT(*) FROM llm_job WHERE rag_test_run_id = :runId", runId)).isZero();
        assertThat(countRows("SELECT COUNT(*) FROM llm_job_item WHERE job_id = :jobId", "jobId", llmJobId)).isZero();
        assertThat(countRows("SELECT COUNT(*) FROM experiment_runs WHERE experiment_run_id = :experimentRunId", "experimentRunId", retrievalExperimentRunId)).isZero();
        assertThat(countRows("SELECT COUNT(*) FROM experiment_runs WHERE experiment_run_id = :experimentRunId", "experimentRunId", answerExperimentRunId)).isZero();
        assertThat(countRows("SELECT COUNT(*) FROM experiment_runs WHERE experiment_run_id = :experimentRunId", "experimentRunId", memoryExperimentRunId)).isZero();
        assertThat(countRows("SELECT COUNT(*) FROM eval_judgments WHERE experiment_run_id = :experimentRunId", "experimentRunId", answerExperimentRunId)).isZero();
        assertThat(countRows("SELECT COUNT(*) FROM retrieval_results WHERE retrieval_result_id = :resultId", "resultId", retrievalResultId)).isZero();
        assertThat(countRows("SELECT COUNT(*) FROM retrieval_results WHERE retrieval_result_id = :resultId", "resultId", retrievalCascadeResultId)).isZero();
        assertThat(countRows("SELECT COUNT(*) FROM rerank_results WHERE rerank_result_id = :resultId", "resultId", rerankResultId)).isZero();
        assertThat(countRows("SELECT COUNT(*) FROM rerank_results WHERE rerank_result_id = :resultId", "resultId", rerankCascadeResultId)).isZero();
        assertThat(countRows("SELECT COUNT(*) FROM online_queries WHERE online_query_id = :onlineQueryId", "onlineQueryId", evalOnlineQueryId)).isZero();
        assertThat(countRows("SELECT COUNT(*) FROM experiment_runs WHERE experiment_run_id = :experimentRunId", "experimentRunId", unrelatedExperimentRunId)).isEqualTo(1L);
    }

    @Test
    void deleteRagTestReturnsBadRequestWhenRunMissing() throws Exception {
        UUID missingRunId = UUID.randomUUID();
        mockMvc.perform(delete("/api/admin/console/rag/tests/{runId}", missingRunId))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("rag test run not found: " + missingRunId));
    }

    @Test
    void deleteEvalDatasetRemovesDatasetItemsAndLinkedTerminalRagRuns() throws Exception {
        UUID datasetId = insertEvalDataset("delete-dataset");
        UUID datasetItemId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        String sampleId = "dataset-delete-sample-001";

        jdbcTemplate.update(
                """
                INSERT INTO eval_samples (
                    sample_id,
                    split,
                    user_query_ko,
                    query_category
                ) VALUES (
                    :sampleId,
                    'test',
                    'dataset delete query',
                    'factoid'
                )
                """,
                new MapSqlParameterSource("sampleId", sampleId)
        );
        jdbcTemplate.update(
                """
                INSERT INTO eval_dataset_item (
                    dataset_item_id,
                    dataset_id,
                    sample_id,
                    query_category,
                    active
                ) VALUES (
                    :datasetItemId,
                    :datasetId,
                    :sampleId,
                    'factoid',
                    TRUE
                )
                """,
                new MapSqlParameterSource()
                        .addValue("datasetItemId", datasetItemId)
                        .addValue("datasetId", datasetId)
                        .addValue("sampleId", sampleId)
        );
        jdbcTemplate.update(
                """
                INSERT INTO rag_test_run (
                    rag_test_run_id,
                    status,
                    dataset_id,
                    generation_method_codes,
                    generation_batch_ids,
                    gating_applied,
                    rewrite_enabled,
                    selective_rewrite,
                    use_session_context,
                    metadata,
                    created_by
                ) VALUES (
                    :runId,
                    'completed',
                    :datasetId,
                    '["A"]'::jsonb,
                    '[]'::jsonb,
                    TRUE,
                    TRUE,
                    TRUE,
                    FALSE,
                    '{}'::jsonb,
                    'test-admin'
                )
                """,
                new MapSqlParameterSource()
                        .addValue("runId", runId)
                        .addValue("datasetId", datasetId)
        );
        jdbcTemplate.update(
                """
                INSERT INTO rag_test_result_summary (
                    rag_test_run_id,
                    recall_at_5,
                    hit_at_5,
                    mrr_at_10,
                    ndcg_at_10,
                    answer_metrics,
                    metrics_json
                ) VALUES (
                    :runId,
                    0.5,
                    1.0,
                    0.7,
                    0.8,
                    '{}'::jsonb,
                    '{}'::jsonb
                )
                """,
                new MapSqlParameterSource("runId", runId)
        );
        jdbcTemplate.update(
                """
                INSERT INTO rag_test_result_detail (rag_test_run_id, sample_id, raw_query)
                VALUES (:runId, :sampleId, 'dataset delete query')
                """,
                new MapSqlParameterSource("runId", runId).addValue("sampleId", sampleId)
        );
        assertThatThrownBy(() -> deleteEvalSample(sampleId)).isInstanceOf(DataIntegrityViolationException.class);

        mockMvc.perform(delete("/api/admin/console/rag/datasets/{datasetId}", datasetId))
                .andExpect(status().isOk());

        assertThat(countRows("SELECT COUNT(*) FROM eval_dataset WHERE dataset_id = :datasetId", "datasetId", datasetId)).isZero();
        assertThat(countRows("SELECT COUNT(*) FROM eval_dataset_item WHERE dataset_id = :datasetId", "datasetId", datasetId)).isZero();
        assertThat(countRows("SELECT COUNT(*) FROM rag_test_run WHERE rag_test_run_id = :runId", runId)).isZero();
        assertThat(countRows("SELECT COUNT(*) FROM rag_test_result_summary WHERE rag_test_run_id = :runId", runId)).isZero();
        assertThat(countRows("SELECT COUNT(*) FROM rag_test_result_detail WHERE rag_test_run_id = :runId", runId)).isZero();
        assertThat(deleteEvalSample(sampleId)).as("an unused sample can still be deleted").isEqualTo(1);
    }

    @Test
    void everyReferenceToAnEvalSampleBlocksItsDeletion() {
        assertThat(jdbcTemplate.queryForList(
                """
                SELECT conrelid::regclass::text || ':' || confdeltype::text
                FROM pg_constraint
                WHERE contype = 'f' AND confrelid = 'eval_samples'::regclass
                """,
                new MapSqlParameterSource(), String.class
        )).containsExactlyInAnyOrder(
                "eval_dataset_item:r", "rag_test_result_detail:r", "rag_rewrite_anchor_eval:r",
                "eval_judgments:r", "retrieval_results:r", "rerank_results:r");
    }

    @Test
    void chunksOfAnotherDomainDoNotBlockAnEmbeddedDomain(@TempDir Path fixtureRoot) throws Exception {
        doReturn(fixtureRoot).when(consoleEnvironment).resolveRepoRoot();
        jdbcTemplate.getJdbcTemplate().execute("TRUNCATE corpus_sources, corpus_runs, corpus_documents CASCADE");
        UUID embedded = insertDomainWithChunk("embedded-domain", true);
        UUID added = insertDomainWithChunk("added-domain", false);

        assertThat(saveDbAnnConfig(embedded)).startsWith("200");
        assertThat(startDbAnnRun(embedded)).startsWith("200");
        assertThat(saveDbAnnConfig(added)).startsWith("400").contains("chunk embeddings are not materialized", "total_chunks=1");
        assertThat(startDbAnnRun(added)).startsWith("409").contains("chunk embedding materialization required", "total_chunks=1");
    }

    private String saveDbAnnConfig(UUID domainId) throws Exception {
        var response = mockMvc.perform(put("/api/admin/chat/config")
                .contentType(APPLICATION_JSON)
                .content("""
                        {"domainId":"%s", "mode":"raw_only", "retrievalBackend":"db_ann"}
                        """.formatted(domainId))).andReturn().getResponse();
        return response.getStatus() + " " + response.getContentAsString();
    }

    private String startDbAnnRun(UUID domainId) throws Exception {
        UUID datasetId = insertEvalDataset("db-ann");
        jdbcTemplate.update("UPDATE eval_dataset SET domain_id = :domainId WHERE dataset_id = :datasetId",
                new MapSqlParameterSource().addValue("domainId", domainId).addValue("datasetId", datasetId));
        var response = mockMvc.perform(post("/api/admin/console/rag/tests/run")
                .contentType(APPLICATION_JSON)
                .content("""
                        {"domainId":"%s", "datasetId":"%s", "syntheticFreeBaseline":true, "retrievalBackend":"db_ann",
                         "retrieverConfig":{"retrieverMode":"dense_only", "denseFallbackEnabled":false,
                          "denseEmbeddingModel":"intfloat/multilingual-e5-small"}}
                        """.formatted(domainId, datasetId))).andReturn().getResponse();
        return response.getStatus() + " " + response.getContentAsString();
    }

    private UUID insertDomainWithChunk(String key, boolean embedded) {
        var params = new MapSqlParameterSource()
                .addValue("domainId", UUID.randomUUID())
                .addValue("runId", UUID.randomUUID())
                .addValue("key", key);
        jdbcTemplate.update("""
                INSERT INTO tech_doc_domain (domain_id, domain_key, display_name) VALUES (:domainId, :key, :key);
                INSERT INTO tech_doc_domain_method_policy (domain_id, method_code, enabled, default_query_language)
                VALUES (:domainId, 'A', TRUE, 'ko');
                INSERT INTO corpus_runs (run_id, run_type, run_status, trigger_type)
                VALUES (:runId, 'import', 'success', 'manual');
                INSERT INTO corpus_sources (source_id, source_type, product_name, source_name, base_url)
                VALUES (:key, 'html', :key, :key, 'https://example.com');
                INSERT INTO corpus_documents (
                    document_id, source_id, product_name, canonical_url, title, raw_checksum, cleaned_checksum,
                    raw_text, cleaned_text, content_type, domain_id
                ) VALUES (:key, :key, :key, 'https://example.com/' || :key, 'T', 'a', 'a', 'x', 'x', 'html', :domainId);
                INSERT INTO corpus_chunks (
                    chunk_id, document_id, chunk_index_in_document, chunk_index_in_section, section_path_text, chunk_text,
                    char_len, token_len, product_name, content_checksum, import_run_id, domain_id
                ) VALUES (:key, :key, 0, 0, 'S', 'text', 4, 1, :key, 'a', :runId, :domainId)
                """, params);
        if (embedded) {
            jdbcTemplate.update("""
                    INSERT INTO chunk_embeddings (chunk_id, embedding_model, embedding_dim, embedding)
                    VALUES (:key, 'intfloat/multilingual-e5-small', 384,
                            CAST('[' || array_to_string(array_fill(0.1::float8, ARRAY[384]), ',') || ']' AS halfvec))
                    """, params);
        }
        return (UUID) params.getValue("domainId");
    }

    @Test
    void registeredRawRunPromotesWithColumnValuesAndLegacyConfigFallbacks(@TempDir Path fixtureRoot) throws Exception {
        doReturn(fixtureRoot).when(consoleEnvironment).resolveRepoRoot();
        UUID datasetId = insertEvalDataset("legacy-runtime-promotion");
        var domain = mockMvc.perform(post("/api/admin/domains")
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {
                                  "domainKey":"legacy-runtime-promotion",
                                  "displayName":"Promotion contract",
                                  "primaryLanguage":"ko",
                                  "sourceLanguage":"en"
                                }
                                """))
                .andExpect(status().isOk())
                .andReturn();
        UUID domainId = UUID.fromString(objectMapper.readTree(domain.getResponse().getContentAsString())
                .at("/domain/domainId").asText());
        var params = new MapSqlParameterSource().addValue("domainId", domainId).addValue("datasetId", datasetId);
        jdbcTemplate.update("UPDATE eval_dataset SET domain_id = :domainId WHERE dataset_id = :datasetId", params);

        mockMvc.perform(put("/api/admin/chat/config")
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"domainId":"%s", "mode":" RAW_ONLY ", "memoryTopN":8, "routerEnabled":true}
                                """.formatted(domainId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("raw_only"));

        var registered = mockMvc.perform(post("/api/admin/console/rag/tests/run")
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {
                                  "domainId":"%s",
                                  "datasetId":"%s",
                                  "syntheticFreeBaseline":true,
                                  "retrievalBackend":"local",
                                  "retrievalTopK":12,
                                  "rerankTopN":4,
                                  "threshold":0,
                                  "agenticRrfK":501
                                }
                                """.formatted(domainId, datasetId)))
                .andExpect(status().isOk())
                .andReturn();
        String runId = objectMapper.readTree(registered.getResponse().getContentAsString())
                .path("ragTestRunId").asText();
        params.addValue("runId", UUID.fromString(runId));
        var recorded = objectMapper.readTree(jdbcTemplate.queryForObject(
                "SELECT config_json::text FROM rag_test_run_config WHERE rag_test_run_id = :runId",
                params, String.class));
        assertThat(recorded.path("memory_top_n").asInt()).isEqualTo(5);
        assertThat(recorded.path("rewrite_candidate_count").asInt()).isEqualTo(2);
        assertThat(recorded.path("agentic_max_subqueries").asInt()).isEqualTo(4);
        assertThat(recorded.path("agentic_rrf_k").asInt()).isEqualTo(500);
        assertThat(recorded.path("rewrite_rule").asText()).isEqualTo("confidence_delta");

        jdbcTemplate.update("UPDATE rag_test_run SET status = 'completed' WHERE rag_test_run_id = :runId", params);
        jdbcTemplate.update("""
                UPDATE rag_test_run_config
                SET config_json = '{"router_enabled":false,"memory_top_n":null}'::jsonb
                WHERE rag_test_run_id = :runId
                """, params);
        mockMvc.perform(post("/api/admin/chat/config/apply-rag-run")
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"ragTestRunId":"%s"}
                                """.formatted(runId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("raw_only"))
                .andExpect(jsonPath("$.sourceGatingBatchId").value(nullValue()))
                .andExpect(jsonPath("$.sourceGatingBatchIds").isEmpty())
                .andExpect(jsonPath("$.retrievalTopK").value(12))
                .andExpect(jsonPath("$.rerankTopN").value(4))
                .andExpect(jsonPath("$.rewriteThreshold").value(0.0))
                .andExpect(jsonPath("$.memoryTopN").value(8))
                .andExpect(jsonPath("$.routerEnabled").value(false));

        mockMvc.perform(get("/api/chat/readiness").param("domain_id", domainId.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("raw_only"))
                .andExpect(jsonPath("$.readyForRewrite").value(true))
                .andExpect(jsonPath("$.blockingReasons").isEmpty());
    }

    @Test
    void officialEvalRejectsCompletedSnapshotWithoutMemory() throws Exception {
        var domainResponse = mockMvc.perform(post("/api/admin/domains")
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"domainKey":"official-missing-memory", "displayName":"Official snapshot",
                                 "primaryLanguage":"ko", "sourceLanguage":"en"}
                                """))
                .andExpect(status().isOk())
                .andReturn();
        UUID domainId = UUID.fromString(objectMapper.readTree(domainResponse.getResponse().getContentAsString())
                .at("/domain/domainId").asText());
        UUID batchId = insertCompletedGatingBatch("A", "full_gating");
        var params = new MapSqlParameterSource("batchId", batchId).addValue("domainId", domainId);
        UUID runId = jdbcTemplate.queryForObject("""
                UPDATE quality_gating_batch SET domain_id = :domainId WHERE gating_batch_id = :batchId
                RETURNING source_gating_run_id
                """, params, UUID.class);
        mockMvc.perform(put("/api/admin/chat/config")
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"domainId":"%s", "mode":"raw_only"}
                                """.formatted(domainId)))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/rag/eval/retrieval")
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"domainId":"%s", "query":"How do filters work?", "forcedMode":"selective_rewrite",
                                 "runtimeConfig":{"eval_policy_version":2, "gating_preset":"full_gating",
                                  "generation_strategies":["A"], "source_gating_batch_id":"%s",
                                  "source_gating_run_id":"%s", "readyForRewrite":true}}
                                """.formatted(domainId, batchId, runId)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("eval_snapshot_not_ready"))
                .andExpect(jsonPath("$.detail").value(containsString("no built synthetic memory")));
    }

    @Test
    void officialGatingComparisonRegistersThreeSelectiveSnapshots(@TempDir Path fixtureRoot) throws Exception {
        doReturn(fixtureRoot).when(consoleEnvironment).resolveRepoRoot();
        doReturn(null).when(consoleEnvironment).readEnv(anyString());
        doReturn("fixture-key").when(consoleEnvironment).readEnv("OPENAI_API_KEY");
        UUID datasetId = insertEvalDataset("spring-official-gating-policy");
        UUID ungated = insertCompletedGatingBatch("A", "ungated");
        UUID ruleOnly = insertCompletedGatingBatch("A", "rule_only");
        UUID fullGating = insertCompletedGatingBatch("A", "full_gating");

        var registered = mockMvc.perform(post("/api/admin/console/rag/tests/run")
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {
                                  "datasetId":"%s",
                                  "methodCodes":["A"],
                                  "officialRun":true,
                                  "officialComparisonType":"gating_effect",
                                  "gatingApplied":true,
                                  "gatingPreset":"full_gating",
                                  "comparisonGatingBatchIds":{"ungated":"%s","rule_only":"%s","full_gating":"%s"},
                                  "rewriteEnabled":false,
                                  "selectiveRewrite":false,
                                  "llmModel":"gemini-2.5-flash-lite",
                                  "rewriteLlmModel":"gpt-4.1-mini",
                                  "rewriteFailurePolicy":"fail_run"
                                }
                                """.formatted(datasetId, ungated, ruleOnly, fullGating)))
                .andExpect(status().isOk())
                .andReturn();
        UUID runId = UUID.fromString(objectMapper.readTree(registered.getResponse().getContentAsString())
                .path("ragTestRunId").asText());
        var recorded = objectMapper.readTree(jdbcTemplate.queryForObject(
                "SELECT config_json::text FROM rag_test_run_config WHERE rag_test_run_id = :runId",
                new MapSqlParameterSource("runId", runId), String.class));
        assertThat(recorded.path("eval_policy_version").asInt()).isEqualTo(2);
        assertThat(recorded.path("rewrite_enabled").asBoolean()).isTrue();
        assertThat(recorded.path("selective_rewrite").asBoolean()).isTrue();
        assertThat(recorded.path("rewrite_failure_policy").asText()).isEqualTo("skip_to_raw");
        assertThat(recorded.path("llm_rewrite_model").asText()).isEqualTo("gpt-4.1-mini");
        assertThat(recorded.path("llm_rewrite_provider").asText()).isEqualTo("openai");
        assertThat(recorded.path("answer_eval_mode").asText()).isEqualTo("selective_rewrite_full_gating");
        assertThat(recorded.path("retrieval_modes")).extracting(mode -> mode.asText()).containsExactly(
                "raw_only", "selective_rewrite_ungated", "selective_rewrite_rule_only", "selective_rewrite_full_gating"
        );
        assertThat(recorded.at("/comparison_snapshots/ungated/gating_batch_id").asText()).isEqualTo(ungated.toString());
        assertThat(recorded.at("/comparison_snapshots/rule_only/gating_batch_id").asText()).isEqualTo(ruleOnly.toString());
        assertThat(recorded.at("/comparison_snapshots/full_gating/gating_batch_id").asText()).isEqualTo(fullGating.toString());
    }

    @Test
    void adminRegistrationStateFailureRemainsConflict(@TempDir Path fixtureRoot) throws Exception {
        UUID datasetId = insertEvalDataset("admin-conflict");
        Path file = Files.createFile(fixtureRoot.resolve("occupied"));
        doReturn(file).when(consoleEnvironment).resolveRepoRoot();

        mockMvc.perform(post("/api/admin/console/rag/tests/run")
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"datasetId":"%s", "syntheticFreeBaseline":true, "retrievalBackend":"local"}
                                """.formatted(datasetId)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.title").value("요청 충돌"))
                .andExpect(jsonPath("$.detail").value(containsString("failed to write experiment config")));
    }

    @Test
    void runRagRejectsCatalogOutOfAllowlistLlmModel() throws Exception {
        UUID datasetId = insertEvalDataset("spring-rag-invalid-llm-model");
        mockMvc.perform(post("/api/admin/console/rag/tests/run")
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {
                                  "datasetId": "%s",
                                  "methodCodes": ["A"],
                                  "llmModel": "not-allowed-model"
                                }
                                """.formatted(datasetId)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("llm_model is not allowed by catalog: not-allowed-model"));
    }

    @Test
    void runRagRejectsOutOfRangeExecutionSettingsBeforeRegisteringRun() throws Exception {
        UUID datasetId = insertEvalDataset("spring-rag-invalid-execution-settings");
        mockMvc.perform(post("/api/admin/console/rag/tests/run")
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {
                                  "datasetId": "%s",
                                  "methodCodes": ["A"],
                                  "rewriteCandidateCount": 3
                                }
                                """.formatted(datasetId)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("rewriteCandidateCount must be between 1 and 2"));
        assertThat(countRows("SELECT COUNT(*) FROM rag_test_run WHERE dataset_id = :datasetId", "datasetId", datasetId))
                .isZero();
    }

    @Test
    void runRagRejectsCatalogOutOfAllowlistDenseModel() throws Exception {
        UUID datasetId = insertEvalDataset("spring-rag-invalid-dense-model");
        mockMvc.perform(post("/api/admin/console/rag/tests/run")
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {
                                  "datasetId": "%s",
                                  "methodCodes": ["A"],
                                  "retrieverConfig": {
                                    "retrieverMode": "dense_only",
                                    "denseEmbeddingModel": "not-allowed-dense-model"
                                  }
                                }
                                """.formatted(datasetId)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("dense_embedding_model is not allowed by catalog: not-allowed-dense-model"));
    }

    @Test
    void runRagRejectsEnglishSyntheticMethodWithKoreanEvalLanguage() throws Exception {
        UUID datasetId = insertEvalDataset("spring-rag-e-ko-language-mismatch");
        mockMvc.perform(post("/api/admin/console/rag/tests/run")
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {
                                  "datasetId": "%s",
                                  "evalQueryLanguage": "ko",
                                  "methodCodes": ["E"]
                                }
                                """.formatted(datasetId)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(containsString(
                        "method_code E is not allowed for eval_query_language=ko"
                )));
    }

    @Test
    void runRagRewriteEnabledRequiresRewriteStageApiKey() throws Exception {
        doReturn(null).when(consoleEnvironment).readEnv(anyString());
        UUID datasetId = insertEvalDataset("spring-rag-rewrite-preflight-api-key");
        UUID sourceGatingBatchId = insertCompletedGatingBatch("A", "full_gating");
        String runName = "rewrite-preflight-" + UUID.randomUUID();

        mockMvc.perform(post("/api/admin/console/rag/tests/run")
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {
                                  "datasetId": "%s",
                                  "runName": "%s",
                                  "methodCodes": ["A"],
                                  "gatingApplied": true,
                                  "gatingPreset": "full_gating",
                                  "sourceGatingBatchId": "%s",
                                  "rewriteEnabled": true,
                                  "selectiveRewrite": true,
                                  "llmModel": "gemini-2.5-flash-lite"
                                }
                                """.formatted(datasetId, runName, sourceGatingBatchId)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(
                        "rewrite_enabled=true requires rewrite-stage LLM API key for gemini"
                ));
        assertThat(countRows("SELECT COUNT(*) FROM rag_test_run WHERE run_label = :runLabel", "runLabel", runName)).isZero();
    }

    private UUID insertEvalDataset(String datasetKeySuffix) {
        UUID datasetId = UUID.randomUUID();
        jdbcTemplate.update(
                """
                INSERT INTO eval_dataset (
                    dataset_id,
                    dataset_key,
                    dataset_name,
                    description,
                    version,
                    total_items,
                    category_distribution,
                    single_multi_distribution,
                    metadata
                ) VALUES (
                    :datasetId,
                    :datasetKey,
                    :datasetName,
                    :description,
                    'v1',
                    0,
                    '{}'::jsonb,
                    '{}'::jsonb,
                    '{}'::jsonb
                )
                """,
                new MapSqlParameterSource()
                        .addValue("datasetId", datasetId)
                        .addValue("datasetKey", "test-" + datasetKeySuffix + "-" + datasetId)
                        .addValue("datasetName", "Test Dataset " + datasetKeySuffix)
                        .addValue("description", "integration test dataset")
        );
        return datasetId;
    }

    private UUID insertCompletedGatingBatch(String methodCode, String gatingPreset) {
        UUID methodId = jdbcTemplate.getJdbcTemplate().queryForObject(
                "SELECT generation_method_id FROM synthetic_query_generation_method WHERE method_code = ?",
                UUID.class,
                methodCode
        );
        assertThat(methodId).isNotNull();

        UUID sourceGatingRunId = UUID.randomUUID();
        jdbcTemplate.update(
                """
                INSERT INTO experiment_runs (
                    experiment_run_id,
                    run_label,
                    status,
                    parameters,
                    metrics,
                    started_at,
                    finished_at
                ) VALUES (
                    :experimentRunId,
                    :runLabel,
                    'completed',
                    '{}'::jsonb,
                    '{}'::jsonb,
                    NOW(),
                    NOW()
                )
                """,
                new MapSqlParameterSource()
                        .addValue("experimentRunId", sourceGatingRunId)
                        .addValue("runLabel", "source-gating-run-" + methodCode)
        );

        UUID gatingBatchId = UUID.randomUUID();
        jdbcTemplate.update(
                """
                INSERT INTO quality_gating_batch (
                    gating_batch_id,
                    gating_preset,
                    generation_method_id,
                    source_gating_run_id,
                    stage_config_json,
                    status,
                    created_by
                ) VALUES (
                    :gatingBatchId,
                    :gatingPreset,
                    :generationMethodId,
                    :sourceGatingRunId,
                    '{}'::jsonb,
                    'completed',
                    'test-admin'
                )
                """,
                new MapSqlParameterSource()
                        .addValue("gatingBatchId", gatingBatchId)
                        .addValue("gatingPreset", gatingPreset)
                        .addValue("generationMethodId", methodId)
                        .addValue("sourceGatingRunId", sourceGatingRunId)
        );
        return gatingBatchId;
    }

    private int deleteEvalSample(String sampleId) {
        return jdbcTemplate.update(
                "DELETE FROM eval_samples WHERE sample_id = :sampleId", new MapSqlParameterSource("sampleId", sampleId));
    }

    private long countRows(String sql, UUID runId) {
        return countRows(sql, "runId", runId);
    }

    private long countRows(String sql, String key, Object paramValue) {
        Long rowCount = jdbcTemplate.queryForObject(
                sql,
                new MapSqlParameterSource(key, paramValue),
                Long.class
        );
        return rowCount == null ? 0L : rowCount;
    }
}
