package io.queryforge.backend.admin.console.jobs.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.queryforge.backend.admin.console.jobs.dto.LlmJobDtos;
import io.queryforge.backend.admin.console.jobs.model.ApprovedLlmJob;
import io.queryforge.backend.admin.console.jobs.model.LlmJobType;
import io.queryforge.backend.admin.console.jobs.repository.LlmJobRepository;
import io.queryforge.backend.admin.console.jobs.result.service.LlmJobResultService;
import io.queryforge.backend.admin.console.jobs.service.LlmJobService;
import io.queryforge.backend.rag.experiment.command.dto.ExperimentCommandDtos;
import io.queryforge.backend.rag.experiment.command.service.ExperimentPipelineService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@SpringBootTest
@Testcontainers(disabledWithoutDocker = true)
class LlmJobFinalizationIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres")
    );

    @TempDir
    static Path repoRoot;

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("query-forge.admin.pipeline.repo-root", () -> repoRoot.toString());
    }

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private LlmJobRepository jobs;

    @Autowired
    private LlmJobService worker;

    @Autowired
    private LlmJobResultService resultService;

    @MockitoBean(name = "llmJobExecutor")
    private ExecutorService executor;

    @MockitoBean
    private ExperimentPipelineService pipeline;

    @BeforeEach
    void createReportDirectories() throws IOException {
        Files.createDirectories(repoRoot.resolve("pipeline"));
        Files.writeString(repoRoot.resolve("pipeline/cli.py"), "");
        Files.createDirectories(repoRoot.resolve("data/reports"));
    }

    @ParameterizedTest
    @EnumSource(FailurePoint.class)
    void rollsBackRagResultsAndRetriesWithoutRunningPython(FailurePoint failurePoint) throws Exception {
        RagRun run = createRun();
        writeReport(run);
        jobs.markJobFailed(run.jobId(), "previous failure", objectMapper.createObjectNode());

        String table = failurePoint == FailurePoint.ANCHOR_INSERT ? "rag_rewrite_anchor_eval" : "llm_job";
        String check = failurePoint == FailurePoint.ANCHOR_INSERT
                ? "rag_test_run_id <> '%s'::uuid OR anchor_text <> 'Transactional'".formatted(run.runId())
                : "job_id <> '%s'::uuid OR job_status <> 'completed'".formatted(run.jobId());
        jdbc.execute("ALTER TABLE " + table + " ADD CONSTRAINT reject_finalization CHECK (" + check + ")");
        try {
            retryAndRunWorker(run.jobId());
            LlmJobDtos.LlmJobRow failedJob = job(run);
            assertThat(failedJob.jobStatus()).isEqualTo("failed");
            assertThat(failedJob.errorMessage()).contains("reject_finalization");
            assertThat(runStatus(run)).isEqualTo("failed");
            assertPreviousResults(run);
            assertThat(jobs.findJobItems(run.jobId())).extracting(LlmJobDtos.LlmJobItemRow::itemStatus)
                    .containsExactly("completed");
        } finally {
            jdbc.execute("ALTER TABLE " + table + " DROP CONSTRAINT reject_finalization");
        }

        retryAndRunWorker(run.jobId());

        assertThat(job(run).jobStatus()).isEqualTo("completed");
        assertThat(runStatus(run)).isEqualTo("completed");
        assertThat(summaryMrr(run)).isEqualTo(0.75);
        assertThat(detailIds(run)).hasSize(1).doesNotContain(run.originalDetailId());
        assertThat(anchorTexts(run)).containsExactly("Transactional");
        assertThat(jdbc.queryForObject("""
                SELECT rag_test_result_detail_id FROM rag_rewrite_anchor_eval WHERE rag_test_run_id = ?
                """, UUID.class, run.runId())).isEqualTo(detailIds(run).getFirst());
        verifyNoInteractions(pipeline);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void resumesAnswerWithTheCompletedRetrievalRun(boolean official) throws Exception {
        RagRun run = createRun();
        writeReport(run);
        UUID retrievalRunId = official ? completeOfficialRetrieval(run) : completeExploratoryRetrieval(run);
        String experiment = job(run).experimentName();
        jobs.createJobItem(run.jobId(), 2, "eval-answer",
                objectMapper.createObjectNode().put("command", "eval-answer"), 0);
        jobs.markJobFailed(run.jobId(), "previous failure", objectMapper.createObjectNode());
        var request = new ExperimentCommandDtos.ExperimentCommandRequest("eval-answer", experiment);
        when(pipeline.run(request, run.jobId().toString(), retrievalRunId))
                .thenReturn(new ExperimentCommandDtos.ExperimentCommandResponse(
                        "eval-answer", experiment, 0, objectMapper.createObjectNode(), "", ""
                ));

        retryAndRunWorker(run.jobId());

        assertThat(job(run).jobStatus()).isEqualTo("completed");
        verify(pipeline).run(request, run.jobId().toString(), retrievalRunId);
        verifyNoMoreInteractions(pipeline);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void recoversUnavailableRetrievalWithANewRun(boolean autoRetry) throws Exception {
        RagRun run = createRun();
        writeReport(run);
        String experiment = job(run).experimentName();
        String executionKey = run.jobId().toString();
        UUID oldRunId = completeOfficialRetrieval(run);
        UUID newRunId = insertRetrievalRun();
        UUID memoryItemId = jobs.createJobItem(run.jobId(), 0, "build-memory", objectMapper.createObjectNode(), 0);
        jobs.markItemCompleted(memoryItemId, objectMapper.createObjectNode().put("completed_snapshot", true));
        jobs.createJobItem(run.jobId(), 2, "eval-answer", objectMapper.createObjectNode(), 0);
        jdbc.update("UPDATE llm_job SET max_retries = 1, retry_count = ? WHERE job_id = ?", autoRetry ? 0 : 1, run.jobId());
        jobs.markJobFailed(run.jobId(), "previous failure", objectMapper.createObjectNode());
        var answer = new ExperimentCommandDtos.ExperimentCommandRequest("eval-answer", experiment);
        var retrieval = new ExperimentCommandDtos.ExperimentCommandRequest("eval-retrieval", experiment);
        var error = objectMapper.createObjectNode()
                .put("failure_category", "retrieval_context_unavailable")
                .put("error", autoRetry ? "Retrieval context missing" : "Invalid retrieval context")
                .put("recovery_config_hash", "original-config");
        when(pipeline.run(answer, executionKey, oldRunId)).thenReturn(commandResponse(answer, 1, error));
        when(pipeline.run(retrieval, executionKey)).thenAnswer(invocation -> {
            worker.retryJob(run.jobId());
            assertThat(jobs.findJobItems(run.jobId()).get(1).itemStatus()).isEqualTo("running");
            return commandResponse(retrieval, 0, officialRetrievalResult(run, newRunId));
        });
        when(pipeline.run(answer, executionKey, newRunId)).thenReturn(commandResponse(answer, 0, objectMapper.createObjectNode()));
        var submittedWorkers = new LinkedBlockingQueue<Runnable>();
        doAnswer(invocation -> {
            submittedWorkers.add(invocation.getArgument(0));
            return null;
        }).when(executor).execute(any(Runnable.class));

        worker.retryJob(run.jobId());
        jdbc.update("UPDATE llm_job SET next_run_at = TIMESTAMPTZ '2000-01-01 00:00:00+00' WHERE job_id = ?", run.jobId());
        Instant firstRunAt = job(run).nextRunAt();
        Runnable firstWorker = submittedWorkers.poll(2, TimeUnit.SECONDS);
        assertThat(firstWorker).isNotNull();
        firstWorker.run();

        assertThat(job(run).jobStatus()).isEqualTo(autoRetry ? "queued" : "failed");
        assertThat(job(run).retryCount()).isEqualTo(1);
        assertThat(jobs.findJobItems(run.jobId())).extracting(LlmJobDtos.LlmJobItemRow::itemStatus)
                .containsExactly("completed", autoRetry ? "queued" : "failed", autoRetry ? "queued" : "failed");
        if (autoRetry) {
            Instant nextRunAt = job(run).nextRunAt();
            worker.retryJob(run.jobId());
            assertThat(job(run).nextRunAt()).isEqualTo(nextRunAt);
            assertThat(jobs.tryMarkJobRunning(run.jobId(), firstRunAt)).isFalse();
        } else {
            assertThat(job(run).errorMessage()).contains("Invalid retrieval context");
            worker.retryJob(run.jobId());
            jdbc.update("UPDATE llm_job SET next_run_at = TIMESTAMPTZ '2000-01-01 00:00:00+00' WHERE job_id = ?", run.jobId());
        }
        Runnable recoveryWorker = submittedWorkers.poll(12, TimeUnit.SECONDS);
        assertThat(recoveryWorker).isNotNull();
        recoveryWorker.run();

        assertThat(job(run).jobStatus()).isEqualTo("completed");
        assertThat(runStatus(run)).isEqualTo("completed");
        assertThat(jdbc.queryForObject("SELECT source_experiment_run_id FROM rag_test_run WHERE rag_test_run_id = ?",
                UUID.class, run.runId())).isEqualTo(newRunId);
        var items = jobs.findJobItems(run.jobId());
        assertThat(items).extracting(LlmJobDtos.LlmJobItemRow::itemStatus).containsExactly("completed", "completed", "completed");
        assertThat(items.getFirst().resultJson().path("completed_snapshot").asBoolean()).isTrue();
        assertThat(items.get(1).resultJson().path("experiment_run_id").asText()).isEqualTo(newRunId.toString());
        assertThat(items.get(1).checkpointJson().at("/last_failure/result/experiment_run_id").asText())
                .isEqualTo(oldRunId.toString());
        assertThat(jdbc.queryForObject("SELECT status FROM experiment_runs WHERE experiment_run_id = ?",
                String.class, oldRunId)).isEqualTo("completed");
        var order = inOrder(pipeline);
        order.verify(pipeline).run(answer, executionKey, oldRunId);
        order.verify(pipeline).run(retrieval, executionKey);
        order.verify(pipeline).run(answer, executionKey, newRunId);
        verifyNoMoreInteractions(pipeline);
    }

    @Test
    void retriesAnOrdinaryAnswerFailureWithTheSameRetrievalRun() throws Exception {
        RagRun run = createRun();
        writeReport(run);
        UUID retrievalRunId = completeOfficialRetrieval(run);
        jobs.createJobItem(run.jobId(), 2, "eval-answer", objectMapper.createObjectNode(), 0);
        jobs.markJobFailed(run.jobId(), "previous failure", objectMapper.createObjectNode());
        var answer = new ExperimentCommandDtos.ExperimentCommandRequest("eval-answer", job(run).experimentName());
        when(pipeline.run(answer, run.jobId().toString(), retrievalRunId)).thenReturn(
                commandResponse(answer, 1, objectMapper.createObjectNode()),
                commandResponse(answer, 0, objectMapper.createObjectNode()));

        retryAndRunWorker(run.jobId());
        assertThat(job(run).jobStatus()).isEqualTo("failed");
        assertThat(jobs.findJobItems(run.jobId()).getFirst().itemStatus()).isEqualTo("completed");
        retryAndRunWorker(run.jobId());

        assertThat(job(run).jobStatus()).isEqualTo("completed");
        verify(pipeline, times(2)).run(answer, run.jobId().toString(), retrievalRunId);
        verifyNoMoreInteractions(pipeline);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void recordsConfigurationMismatchWithoutReopeningRetrieval(boolean artifactMissing) throws Exception {
        RagRun run = createRun();
        UUID retrievalRunId = completeOfficialRetrieval(run);
        jobs.createJobItem(run.jobId(), 2, "eval-answer", objectMapper.createObjectNode(), 0);
        jdbc.update("UPDATE llm_job SET max_retries = 1 WHERE job_id = ?", run.jobId());
        jobs.markJobFailed(run.jobId(), "previous failure", objectMapper.createObjectNode());
        var answer = new ExperimentCommandDtos.ExperimentCommandRequest("eval-answer", job(run).experimentName());
        var error = objectMapper.createObjectNode()
                .put("failure_category", artifactMissing ? "retrieval_context_unavailable" : "retrieval_context_mismatch")
                .put("error", artifactMissing ? "Retrieval context missing" : "Retrieval context config_hash mismatch")
                .put("recovery_config_hash", "changed-config");
        when(pipeline.run(answer, run.jobId().toString(), retrievalRunId)).thenReturn(commandResponse(answer, 1, error));

        retryAndRunWorker(run.jobId());

        assertThat(job(run).jobStatus()).isEqualTo("failed");
        assertThat(job(run).errorMessage()).contains("config_hash mismatch");
        assertThat(job(run).resultJson().path("failure_category").asText()).isEqualTo("retrieval_context_mismatch");
        assertThat(jobs.findJobItems(run.jobId()).getFirst().itemStatus()).isEqualTo("completed");
        verify(pipeline).run(answer, run.jobId().toString(), retrievalRunId);
        verifyNoMoreInteractions(pipeline);
    }

    @ParameterizedTest
    @CsvSource({
            "llm_request_rejected, LlmRequestRejectedError: rejected [category=llm_request_rejected status=402]",
            "llm_provider_quota_reached, LlmProviderQuotaReachedError: used up [category=llm_provider_quota_reached status=429]",
            "llm_daily_limit_reached, LlmCallBlockedError: limit [category=llm_daily_limit_reached]",
            "llm_job_call_limit_reached, LlmCallBlockedError: approved [category=llm_job_call_limit_reached]",
            "llm_price_not_configured, 'JavaRetrievalClientError: llm_price_not_configured: no price'",
    })
    void doesNotRetryARejectedOrBlockedGenerationAndKeepsItsQueries(String category, String error) {
        UUID batchId = UUID.randomUUID();
        UUID sourceRunId = UUID.randomUUID();
        jdbc.update("INSERT INTO experiment_runs (experiment_run_id, run_label, status) VALUES (?, 'generation', 'running')",
                sourceRunId);
        jdbc.update("""
                INSERT INTO synthetic_query_generation_batch (batch_id, generation_method_id, version_name)
                SELECT ?, generation_method_id, 'generation' FROM synthetic_query_generation_method WHERE method_code = 'A'
                """, batchId);
        jdbc.update("""
                INSERT INTO synthetic_queries_raw_a (synthetic_query_id, experiment_run_id, generation_batch_id,
                    answerability_type, query_text, query_type, generation_strategy)
                VALUES (?, ?, ?, 'single', 'Transactional 설정 방법', 'standard', 'A')
                """, "query_" + batchId, sourceRunId, batchId);
        var emptyJson = objectMapper.createObjectNode();
        // -1 means that a generation job is retried without a limit.
        UUID jobId = jobs.createJob(LlmJobType.GENERATE_SYNTHETIC_QUERY.name(), "generate-queries", "generation",
                emptyJson, batchId, null, null, 1, -1, "test");
        jobs.createJobItem(jobId, 1, "generate-queries", emptyJson, 0);
        jobs.markJobFailed(jobId, "previous failure", emptyJson);
        when(pipeline.run(any(), any())).thenReturn(new ExperimentCommandDtos.ExperimentCommandResponse(
                "generate-queries", "generation", 1, emptyJson, "", "attempt failed [category=request_failed]\n" + error));

        retryAndRunWorker(jobId);

        LlmJobDtos.LlmJobRow job = jobs.findJob(jobId).orElseThrow();
        assertThat(job.jobStatus()).isEqualTo("failed");
        assertThat(job.errorMessage()).contains(error);
        assertThat(job.resultJson().path("failure_category").asText()).isEqualTo(category);
        assertThat(job.resultJson().at("/retry_policy/max_retries_for_category").asInt(-1)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM synthetic_queries_raw_a WHERE generation_batch_id = ?",
                Long.class, batchId)).isEqualTo(1);
    }

    @Test
    void stopsRetryingMalformedAnswersAndKeepsTheQueries() {
        UUID batchId = createGenerationBatchWithOneQuery();
        var emptyJson = objectMapper.createObjectNode();
        UUID jobId = jobs.createJob(LlmJobType.GENERATE_SYNTHETIC_QUERY.name(), "generate-queries", "generation",
                emptyJson, batchId, null, null, 1, -1, "test");
        jobs.createJobItem(jobId, 1, "generate-queries", emptyJson, -1);
        jobs.markJobFailed(jobId, "previous failure", emptyJson);
        failGenerationWith("invalid_json");

        jdbc.update("UPDATE llm_job SET retry_count = 2 WHERE job_id = ?", jobId);
        retryAndRunWorker(jobId);
        assertThat(jobs.findJob(jobId).orElseThrow().jobStatus()).isEqualTo("queued");

        jobs.markJobFailed(jobId, "previous failure", emptyJson);
        retryAndRunWorker(jobId);
        assertThat(jobs.findJob(jobId).orElseThrow().jobStatus()).isEqualTo("failed");
        assertThat(generatedQueries(batchId)).isEqualTo(1);
    }

    @Test
    void keepsThePaidQueriesOfAnApprovedJobAndLimitsItsCalls() {
        UUID batchId = createGenerationBatchWithOneQuery();
        failGenerationWith("request_failed");

        UUID jobId = worker.createGenerationJob(batchId, "generation", "test", new ApprovedLlmJob(12, 0));
        assertThat(jobs.findJob(jobId).orElseThrow().commandArgs().path("max_llm_calls").asInt()).isEqualTo(12);
        runQueuedWorker(jobId);

        assertThat(jobs.findJob(jobId).orElseThrow().jobStatus()).isEqualTo("failed");
        assertThat(generatedQueries(batchId)).isEqualTo(1);

        clearInvocations(executor);
        worker.retryJob(jobId);
        worker.cancelJob(jobId);
        runQueuedWorker(jobId);
        assertThat(jobs.findJob(jobId).orElseThrow().jobStatus()).isEqualTo("cancelled");
        assertThat(generatedQueries(batchId)).isEqualTo(1);
    }

    @Test
    void completesAMemoryBuildThatBelongsToNoRagTest() {
        when(pipeline.run(any(), any())).thenReturn(new ExperimentCommandDtos.ExperimentCommandResponse(
                "build-memory", "memory", 0, objectMapper.createObjectNode().put("memory_entries", 3), "", ""));

        UUID jobId = worker.createMemoryBuildJob("memory", "test");
        runQueuedWorker(jobId);

        LlmJobDtos.LlmJobRow job = jobs.findJob(jobId).orElseThrow();
        assertThat(job.jobStatus()).isEqualTo("completed");
        assertThat(job.resultJson().at("/build-memory/memory_entries").asInt()).isEqualTo(3);
    }

    private UUID createGenerationBatchWithOneQuery() {
        UUID batchId = UUID.randomUUID();
        UUID sourceRunId = UUID.randomUUID();
        jdbc.update("INSERT INTO experiment_runs (experiment_run_id, run_label, status) VALUES (?, 'generation', 'running')",
                sourceRunId);
        jdbc.update("""
                INSERT INTO synthetic_query_generation_batch (batch_id, generation_method_id, version_name)
                SELECT ?, generation_method_id, 'generation' FROM synthetic_query_generation_method WHERE method_code = 'A'
                """, batchId);
        jdbc.update("""
                INSERT INTO synthetic_queries_raw_a (synthetic_query_id, experiment_run_id, generation_batch_id,
                    answerability_type, query_text, query_type, generation_strategy)
                VALUES (?, ?, ?, 'single', 'Transactional 설정 방법', 'standard', 'A')
                """, "query_" + batchId, sourceRunId, batchId);
        return batchId;
    }

    private void failGenerationWith(String category) {
        when(pipeline.run(any(), any())).thenReturn(new ExperimentCommandDtos.ExperimentCommandResponse(
                "generate-queries", "generation", 1, objectMapper.createObjectNode(), "",
                "LLM request failed [category=" + category + "]"));
    }

    private Long generatedQueries(UUID batchId) {
        return jdbc.queryForObject("SELECT count(*) FROM synthetic_queries_raw_a WHERE generation_batch_id = ?",
                Long.class, batchId);
    }

    @Test
    void preservesGeneratedQueriesAfterAFailedFinalization() {
        UUID batchId = UUID.randomUUID();
        UUID sourceRunId = UUID.randomUUID();
        String queryId = "query_" + batchId;
        jdbc.update("""
                INSERT INTO experiment_runs (experiment_run_id, run_label, status) VALUES (?, 'generation', 'completed')
                """, sourceRunId);
        jdbc.update("""
                INSERT INTO synthetic_query_generation_batch (batch_id, generation_method_id, version_name)
                SELECT ?, generation_method_id, 'generation' FROM synthetic_query_generation_method WHERE method_code = 'A'
                """, batchId);
        jdbc.update("""
                INSERT INTO synthetic_queries_raw_a (synthetic_query_id, experiment_run_id, generation_batch_id,
                    answerability_type, query_text, query_type, generation_strategy)
                VALUES (?, ?, ?, 'single', 'Transactional 설정 방법', 'standard', 'A')
                """, queryId, sourceRunId, batchId);

        var emptyJson = objectMapper.createObjectNode();
        UUID jobId = jobs.createJob(LlmJobType.GENERATE_SYNTHETIC_QUERY.name(), "generate-queries", "generation",
                emptyJson, batchId, null, null, 1, 0, "test");
        UUID itemId = jobs.createJobItem(jobId, 1, "generate-queries", emptyJson, 0);
        jobs.markItemCompleted(itemId, objectMapper.createObjectNode()
                .put("experiment_run_id", sourceRunId.toString()).put("generated_queries", 1));
        jobs.markJobFailed(jobId, "previous failure", emptyJson);

        jdbc.execute("""
                ALTER TABLE llm_job ADD CONSTRAINT reject_finalization
                CHECK (job_id <> '%s'::uuid OR job_status <> 'completed')
                """.formatted(jobId));
        String sourceLinks = "SELECT count(*) FROM synthetic_query_source_link WHERE synthetic_query_id = ?";
        try {
            retryAndRunWorker(jobId);
            assertThat(jobs.findJob(jobId).orElseThrow().jobStatus()).isEqualTo("failed");
            assertThat(jdbc.queryForObject("SELECT generation_batch_id FROM synthetic_queries_raw_a WHERE synthetic_query_id = ?",
                    UUID.class, queryId)).isEqualTo(batchId);
            assertThat(jdbc.queryForObject(sourceLinks, Long.class, queryId)).isZero();
        } finally {
            jdbc.execute("ALTER TABLE llm_job DROP CONSTRAINT reject_finalization");
        }

        retryAndRunWorker(jobId);

        assertThat(jobs.findJob(jobId).orElseThrow().jobStatus()).isEqualTo("completed");
        assertThat(jdbc.queryForObject("SELECT total_generated_count FROM synthetic_query_generation_batch WHERE batch_id = ?",
                Integer.class, batchId)).isEqualTo(1);
        assertThat(jdbc.queryForObject(sourceLinks, Long.class, queryId)).isEqualTo(1);
        verifyNoInteractions(pipeline);
    }

    @Test
    void storesTheModelAndTransportUsedForEachRewrite() throws Exception {
        RagRun run = createRun();
        Files.writeString(run.report(), """
                [{"sample_id": "%s", "mode": "selective_rewrite", "final_query": "settings", "eval_policy_version": 2,
                  "rewrite_rule": {"name": "confidence_delta", "version": 1, "threshold": 0.05},
                  "rewrite_generation": {"attempted": true, "succeeded": false, "provider": "gemini",
                    "model": "fixture-model", "transport": "spring_ai", "failureType": "NETWORK_ERROR"}}]
                """.formatted(run.sampleId()));
        assertThat(jobs.tryMarkJobRunning(run.jobId(), job(run).nextRunAt())).isTrue();

        assertThat(resultService.finalizeJob(job(run), run.results())).isEqualTo("completed");

        JsonNode generation = objectMapper.readTree(jdbc.queryForObject("""
                SELECT metric_contribution->'rewrite_generation' FROM rag_test_result_detail WHERE rag_test_run_id = ?
                """, String.class, run.runId()));
        assertThat(generation.path("model").asText()).isEqualTo("fixture-model");
        assertThat(generation.path("transport").asText()).isEqualTo("spring_ai");
        assertThat(generation.path("failureType").asText()).isEqualTo("NETWORK_ERROR");
        assertThat(jdbc.queryForObject("""
                SELECT metric_contribution->'rewrite_rule'->>'name' FROM rag_test_result_detail WHERE rag_test_run_id = ?
                """, String.class, run.runId())).isEqualTo("confidence_delta");
    }

    @Test
    void storesTheConditionOfARowAndLeavesUnmeasuredScoresEmpty() throws Exception {
        RagRun run = createRun();
        Files.writeString(run.report(), """
                [{"sample_id": "%s", "mode": "selective_rewrite", "final_query": "settings", "raw_confidence": null,
                  "condition": {"rewrite": true, "memory": true, "memoryCount": 3, "anchors": false}}]
                """.formatted(run.sampleId()));
        assertThat(jobs.tryMarkJobRunning(run.jobId(), job(run).nextRunAt())).isTrue();

        assertThat(resultService.finalizeJob(job(run), run.results())).isEqualTo("completed");

        JsonNode contribution = objectMapper.readTree(jdbc.queryForObject("""
                SELECT metric_contribution FROM rag_test_result_detail WHERE rag_test_run_id = ?
                """, String.class, run.runId()));
        assertThat(contribution.path("condition").path("memory").asBoolean()).isTrue();
        assertThat(contribution.path("condition").path("anchors").asBoolean(true)).isFalse();
        assertThat(contribution.path("raw_confidence").isNull()).isTrue();
    }

    @Test
    void failsOnMissingOrInvalidReportAndAcceptsAnEmptyArray() throws Exception {
        RagRun run = createRun();
        assertThat(jobs.tryMarkJobRunning(run.jobId(), job(run).nextRunAt())).isTrue();

        assertThatThrownBy(() -> resultService.finalizeJob(job(run), run.results()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("failed to read rewrite case report");
        Files.writeString(run.report(), "[] []");
        assertThatThrownBy(() -> resultService.finalizeJob(job(run), run.results()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("failed to read rewrite case report");
        Files.writeString(run.report(), "{}");
        assertThatThrownBy(() -> resultService.finalizeJob(job(run), run.results()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("expected a JSON array");
        assertThat(job(run).jobStatus()).isEqualTo("running");
        assertPreviousResults(run);

        Files.writeString(run.report(), "[]");
        assertThat(resultService.finalizeJob(job(run), run.results())).isEqualTo("completed");
        assertThat(detailIds(run)).isEmpty();
        assertThat(anchorTexts(run)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void leavesResultsIntactWhenStopWasRequested(boolean pause) throws Exception {
        RagRun run = createRun();
        writeReport(run);
        assertThat(jobs.tryMarkJobRunning(run.jobId(), job(run).nextRunAt())).isTrue();
        LlmJobDtos.LlmJobRow runningJob = job(run);
        if (pause) {
            jobs.requestPause(run.jobId());
        } else {
            jobs.requestCancel(run.jobId());
        }

        String expectedStatus = pause ? "pause_requested" : "cancel_requested";
        assertThat(resultService.finalizeJob(runningJob, run.results())).isEqualTo(expectedStatus);
        assertThat(job(run).jobStatus()).isEqualTo(expectedStatus);
        assertThat(runStatus(run)).isEqualTo("running");
        assertPreviousResults(run);
    }

    private RagRun createRun() throws IOException {
        UUID runId = UUID.randomUUID();
        UUID detailId = UUID.randomUUID();
        String experimentName = "worker_" + runId;
        String sampleId = "sample_" + runId;
        jdbc.update("""
                INSERT INTO eval_samples (sample_id, split, user_query_ko, query_category)
                VALUES (?, 'test', 'Transactional 설정 방법', 'configuration')
                """, sampleId);
        jdbc.update("""
                INSERT INTO rag_test_run (rag_test_run_id, status, experiment_config_name) VALUES (?, 'running', ?)
                """, runId, experimentName);
        jdbc.update("INSERT INTO rag_test_result_summary (rag_test_run_id, mrr_at_10) VALUES (?, 0.25)", runId);
        jdbc.update("""
                INSERT INTO rag_eval_experiment_record (rag_test_run_id, snapshot_id) VALUES (?, 'previous-snapshot')
                """, runId);
        jdbc.update("""
                INSERT INTO rag_test_result_detail (detail_id, rag_test_run_id, sample_id) VALUES (?, ?, ?)
                """, detailId, runId, sampleId);
        jdbc.update("""
                INSERT INTO rag_rewrite_anchor_eval (rag_test_run_id, rag_test_result_detail_id, sample_id,
                    original_query, final_rewrite_query, anchor_text, normalized_anchor_text, anchor_source)
                VALUES (?, ?, ?, 'old query', 'old rewrite', 'old anchor', 'oldanchor', 'preserved_raw')
                """, runId, detailId, sampleId);

        UUID jobId = jobs.createJob(LlmJobType.RUN_RAG_TEST.name(), "rag-pipeline", experimentName,
                objectMapper.createObjectNode(), null, null, runId, 1, 0, "test");
        UUID itemId = jobs.createJobItem(jobId, 1, "eval-retrieval",
                objectMapper.createObjectNode().put("command", "eval-retrieval"), 0);
        JsonNode retrievalResult = objectMapper.readTree("""
                {"summary": [{"mode": "raw_only", "mrr@10": 0.75}]}
                """);
        jobs.markItemCompleted(itemId, retrievalResult);
        Path report = repoRoot.resolve("data/reports/rewrite_cases_" + experimentName + ".json");
        return new RagRun(runId, jobId, detailId, sampleId, report, Map.of("eval-retrieval", retrievalResult));
    }

    private void writeReport(RagRun run) throws IOException {
        Files.writeString(run.report(), """
                [{"sample_id": "%s", "mode": "selective_rewrite", "final_query": "Transactional settings",
                  "rewrite_applied": true, "anchor_candidates": [{"term": "Transactional", "source": "raw_query"}]}]
                """.formatted(run.sampleId()));
    }

    private UUID insertRetrievalRun() {
        UUID retrievalRunId = UUID.randomUUID();
        jdbc.update("INSERT INTO experiment_runs (experiment_run_id, run_label, status) VALUES (?, 'eval-retrieval', 'completed')",
                retrievalRunId);
        return retrievalRunId;
    }

    private UUID completeOfficialRetrieval(RagRun run) {
        UUID retrievalRunId = insertRetrievalRun();
        jobs.markItemCompleted(jobs.findJobItems(run.jobId()).getFirst().jobItemId(), officialRetrievalResult(run, retrievalRunId));
        return retrievalRunId;
    }

    private UUID completeExploratoryRetrieval(RagRun run) {
        UUID retrievalRunId = insertRetrievalRun();
        ObjectNode result = officialRetrievalResult(run, retrievalRunId).deepCopy();
        result.remove("eval_policy_version");
        result.put("java_retrieval_context_path", "data/reports/retrieval_context/run.json");
        jobs.markItemCompleted(jobs.findJobItems(run.jobId()).getFirst().jobItemId(), result);
        return retrievalRunId;
    }

    private JsonNode officialRetrievalResult(RagRun run, UUID retrievalRunId) {
        return objectMapper.createObjectNode().put("eval_policy_version", 2).put("config_hash", "original-config")
                .put("experiment_run_id", retrievalRunId.toString())
                .set("summary", run.results().get("eval-retrieval").get("summary"));
    }

    private ExperimentCommandDtos.ExperimentCommandResponse commandResponse(
            ExperimentCommandDtos.ExperimentCommandRequest request, int exitCode, JsonNode summary
    ) {
        return new ExperimentCommandDtos.ExperimentCommandResponse(request.command(), request.experiment(), exitCode, summary, "", "");
    }

    private void retryAndRunWorker(UUID jobId) {
        clearInvocations(executor);
        worker.retryJob(jobId);
        runQueuedWorker(jobId);
    }

    private void runQueuedWorker(UUID jobId) {
        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
        verify(executor).execute(task.capture());
        // These tests exercise finalization after a due retry, independently of the container clock.
        jdbc.update("UPDATE llm_job SET next_run_at = TIMESTAMPTZ '2000-01-01 00:00:00+00' WHERE job_id = ?", jobId);
        task.getValue().run();
    }

    private void assertPreviousResults(RagRun run) {
        assertThat(summaryMrr(run)).isEqualTo(0.25);
        assertThat(detailIds(run)).containsExactly(run.originalDetailId());
        assertThat(anchorTexts(run)).containsExactly("old anchor");
        assertThat(jdbc.queryForObject("""
                SELECT snapshot_id FROM rag_eval_experiment_record WHERE rag_test_run_id = ?
                """, String.class, run.runId())).isEqualTo("previous-snapshot");
    }

    private LlmJobDtos.LlmJobRow job(RagRun run) {
        return jobs.findJob(run.jobId()).orElseThrow();
    }

    private String runStatus(RagRun run) {
        return jdbc.queryForObject("SELECT status FROM rag_test_run WHERE rag_test_run_id = ?", String.class, run.runId());
    }

    private Double summaryMrr(RagRun run) {
        return jdbc.queryForObject("SELECT mrr_at_10 FROM rag_test_result_summary WHERE rag_test_run_id = ?",
                Double.class, run.runId());
    }

    private List<UUID> detailIds(RagRun run) {
        return jdbc.queryForList("SELECT detail_id FROM rag_test_result_detail WHERE rag_test_run_id = ?",
                UUID.class, run.runId());
    }

    private List<String> anchorTexts(RagRun run) {
        return jdbc.queryForList("SELECT anchor_text FROM rag_rewrite_anchor_eval WHERE rag_test_run_id = ?",
                String.class, run.runId());
    }

    enum FailurePoint {
        ANCHOR_INSERT,
        JOB_COMPLETION
    }

    private record RagRun(UUID runId, UUID jobId, UUID originalDetailId, String sampleId, Path report,
                          Map<String, JsonNode> results) {
    }
}
