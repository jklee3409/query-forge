package io.queryforge.backend.agent.domainbuild.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.queryforge.backend.admin.console.jobs.dto.LlmJobDtos.LlmJobRow;
import io.queryforge.backend.admin.console.gating.repository.GatingRepository;
import io.queryforge.backend.admin.console.jobs.repository.LlmJobRepository;
import io.queryforge.backend.admin.pipeline.execution.dto.PipelineExecutionDtos.PipelineRunActionResponse;
import io.queryforge.backend.admin.pipeline.execution.service.PipelineAdminService;
import io.queryforge.backend.admin.corpus.run.service.CorpusRunService;
import io.queryforge.backend.agent.analysis.exception.AnalysisException;
import io.queryforge.backend.agent.domainbuild.dto.DomainBuildDtos.BuildView;
import io.queryforge.backend.agent.domainbuild.dto.DomainBuildDtos.PlanChangeRequest;
import io.queryforge.backend.agent.domainbuild.service.DomainBuildApprovalService;
import io.queryforge.backend.agent.domainbuild.service.DomainBuildRunner;
import io.queryforge.backend.agent.domainbuild.service.DomainBuildService;
import io.queryforge.backend.rag.runtime.readiness.dto.ChatReadinessDtos.ChatDomainReadinessResponse;
import io.queryforge.backend.rag.runtime.readiness.service.ChatReadinessService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The collection run and the job workers are replaced, so each test decides how a step ends. */
@SpringBootTest
@Testcontainers(disabledWithoutDocker = true)
class DomainBuildIntegrationTest {

    private static final PlanChangeRequest TWO_CHUNKS = new PlanChangeRequest(2, null, null, null, 0.6, null, null);

    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"));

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
    private DomainBuildService builds;

    @Autowired
    private DomainBuildApprovalService approvals;

    @Autowired
    private DomainBuildRunner runner;

    @Autowired
    private LlmJobRepository jobs;

    @Autowired
    private GatingRepository gatingResults;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private CorpusRunService runService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @MockitoBean
    private PipelineAdminService pipeline;

    @MockitoBean
    private ChatReadinessService readiness;

    @MockitoBean(name = "llmJobExecutor")
    private ExecutorService executor;

    private UUID domainId;
    private UUID runId;

    @BeforeEach
    void registerSite() throws IOException {
        copyProjectFiles();
        domainId = UUID.randomUUID();
        String sourceId = "site-" + domainId;
        Path sites = Files.createDirectories(repoRoot.resolve("data/sources"));
        Files.writeString(sites.resolve(sourceId + ".yaml"), "source_id: " + sourceId + "\ncollection_profile: general\n");
        jdbc.update("""
                INSERT INTO tech_doc_domain (domain_id, domain_key, display_name, primary_language, source_language)
                VALUES (?, ?, 'Site', 'ko', 'en')
                """, domainId, sourceId);
        jdbc.update("""
                INSERT INTO corpus_sources (source_id, source_type, product_name, source_name, base_url)
                VALUES (?, 'html', 'site', 'site', 'https://example.com')
                """, sourceId);
        jdbc.update("INSERT INTO tech_doc_domain_source (domain_id, source_id) VALUES (?, ?)", domainId, sourceId);
        jdbc.update("""
                INSERT INTO tech_doc_domain_method_policy (domain_id, method_code, default_query_language)
                VALUES (?, 'C', 'ko')
                """, domainId);
        jdbc.update("INSERT INTO chat_runtime_config (domain_id) VALUES (?)", domainId);
        runId = insertRun("queued");

        when(pipeline.startFullIngest(any())).thenAnswer(call -> new PipelineRunActionResponse(runId, "full_ingest", "queued", ""));
        when(pipeline.getRun(any())).thenAnswer(call -> runService.getRunDetail(call.getArgument(0)));
        when(pipeline.getRunSteps(any())).thenReturn(List.of());
    }

    @Test
    void collectsAndThenWaitsForAnApprovalWithoutAnyPaidJob() {
        BuildView build = builds.start(domainId.toString(), "first", "mcp");
        assertThat(builds.start(domainId.toString(), "first", "mcp").buildId()).isEqualTo(build.buildId());
        assertProblem("conflict", () -> builds.start(domainId.toString(), "second", "mcp"));

        runner.advance(build.buildId());
        runner.advance(build.buildId());
        assertThat(builds.get(build.buildId()).status()).isEqualTo("collecting");

        finishCollection(3);
        runner.advance(build.buildId());

        BuildView waiting = builds.get(build.buildId());
        assertThat(waiting.status()).isEqualTo("waiting_approval");
        assertThat(waiting.approvalUrl()).endsWith("/admin/domains/" + domainId + "/build");
        assertThat(waiting.steps().getFirst().result().path("chunks").asInt()).isEqualTo(3);
        assertThat(waiting.approval().kind()).isEqualTo("pilot");
        assertThat(waiting.approval().chunkCount()).isEqualTo(3);
        // Two summaries and one call for the queries of a chunk, then one check for all of them.
        assertThat(waiting.approval().generation().expectedCalls()).isEqualTo(9);
        assertThat(waiting.approval().generation().maxCalls()).isEqualTo(11);
        assertThat(waiting.approval().gating().expectedCalls()).isEqualTo(3);
        assertThat(waiting.approval().total().expectedCostUsd()).isPositive()
                .isLessThan(waiting.approval().total().maxCostUsd());
        assertThat(waiting.approval().budget().expectedCostOverRemaining()).isFalse();
        assertThat(jobCount()).isZero();
    }

    @Test
    void waitsWhileAnotherCollectionRunsAndReportsAFailedOne() {
        when(pipeline.startFullIngest(any())).thenThrow(new IllegalStateException("busy"));
        UUID buildId = builds.start(domainId.toString(), "key", "tester").buildId();
        runner.advance(buildId);
        assertThat(builds.get(buildId).status()).isEqualTo("registered");

        doAnswer(call -> new PipelineRunActionResponse(runId, "full_ingest", "queued", ""))
                .when(pipeline).startFullIngest(any());
        runner.advance(buildId);
        jdbc.update("UPDATE corpus_runs SET run_status = 'failed', error_message = E'Traceback\\nValueError: blocked' WHERE run_id = ?",
                runId);
        runner.advance(buildId);

        BuildView failed = builds.get(buildId);
        assertThat(failed.status()).isEqualTo("failed");
        assertThat(failed.failedStep()).isEqualTo("collecting");
        assertThat(failed.errorMessage()).isEqualTo("ValueError: blocked");
        assertThat(failed.canRetry()).isTrue();

        UUID secondRun = insertRun("running");
        when(pipeline.retryRun(runId)).thenReturn(new PipelineRunActionResponse(secondRun, "full_ingest", "queued", ""));
        BuildView retried = approvals.retry(buildId);
        assertThat(retried.status()).isEqualTo("collecting");
        assertThat(retried.steps().getFirst().pipelineRunId()).isEqualTo(secondRun);
    }

    @Test
    void runsOnlyThePlanThatWasApproved() throws IOException {
        UUID buildId = waitingBuild();
        String firstHash = builds.get(buildId).approval().planHash();
        BuildView changed = approvals.changePlan(buildId, TWO_CHUNKS);
        assertThat(changed.approval().planHash()).isNotEqualTo(firstHash);
        assertThat(changed.approval().queryCount()).isEqualTo(4);
        assertThat(changed.approval().finalScoreThreshold()).isEqualTo(0.6);

        assertProblem("conflict", () -> approvals.approve(buildId, firstHash, "tester"));
        assertThat(jobCount()).isZero();

        BuildView approved = approvals.approve(buildId, changed.approval().planHash(), "tester");
        assertThat(approved.status()).isEqualTo("generating");
        assertThat(approved.approval().status()).isEqualTo("approved");
        assertThat(approved.approval().decidedBy()).isEqualTo("tester");
        assertProblem("conflict", () -> approvals.approve(buildId, changed.approval().planHash(), "tester"));
        assertThat(jobCount()).isEqualTo(1);

        LlmJobRow job = job(approved);
        assertThat(job.commandArgs().path("max_llm_calls").asInt()).isEqualTo(8);
        assertThat(job.maxRetries()).isEqualTo(2);
        Map<String, Object> config = experimentConfig(job);
        assertThat((List<?>) config.get("chunk_ids")).hasSize(2);
        assertThat(config).containsEntry("queries_per_chunk", 2).containsEntry("max_total_queries", 4)
                .containsEntry("llm_call_unit", "chunk")
                .containsEntry("llm_fallback_models", config.get("llm_model"));
    }

    @Test
    void rejectsPlansOutsideTheLimits() {
        UUID buildId = waitingBuild();
        for (PlanChangeRequest change : List.of(
                new PlanChangeRequest(101, null, null, null, null, null, null),
                new PlanChangeRequest(null, 6, null, null, null, null, null),
                new PlanChangeRequest(null, null, "gemini-2.5-flash", null, null, null, null),
                new PlanChangeRequest(null, null, null, 1.5, null, null, null), exclude("/no-such-folder/"),
                exclude("https://example.com/docs/"), exclude("/"))) {
            assertProblem("invalid_argument", () -> approvals.changePlan(buildId, change));
        }
    }

    @Test
    void expiresAnOldApprovalAndAsksAgain() {
        UUID buildId = waitingBuild();
        String hash = builds.get(buildId).approval().planHash();
        jdbc.update("UPDATE domain_build_approval SET expires_at = NOW() - INTERVAL '1 second' WHERE build_id = ?", buildId);

        assertProblem("conflict", () -> approvals.approve(buildId, hash, "tester"));
        runner.advance(buildId);
        assertThat(builds.get(buildId).status()).isEqualTo("expired");

        BuildView renewed = approvals.retry(buildId);
        assertThat(renewed.status()).isEqualTo("waiting_approval");
        assertThat(renewed.approval().status()).isEqualTo("pending");
        assertThat(jobCount()).isZero();
    }

    @Test
    void goesThroughTheJobsToReady() throws IOException {
        UUID buildId = generatingBuild();
        UUID gatingJob = finishGeneration(buildId);
        BuildView gating = builds.get(buildId);
        assertThat(gating.status()).isEqualTo("gating");
        assertThat(jobs.findJob(gatingJob).orElseThrow().commandArgs().path("max_llm_calls").asInt()).isEqualTo(3);
        // The keys and values that the pipeline reads, including the ones with an underscore in the application settings.
        assertThat(experimentConfig(jobs.findJob(gatingJob).orElseThrow()))
                .containsEntry("llm_call_unit", "chunk")
                .containsEntry("dedup_scope", "domain")
                .containsEntry("domain_id", domainId.toString())
                .containsEntry("rule_short_query_types", List.of("short_user"))
                .containsEntry("llm_self_eval_max_output_tokens", 1024)
                .containsEntry("self_eval_min_scores", Map.of(
                        "grounded", 4, "answerable", 4, "user_like", 4, "naturalness", 4, "copy_control", 3));
        assertThat(jdbc.queryForObject("""
                SELECT stage_config_json ->> 'utility_chunk_scope' FROM quality_gating_batch WHERE gating_batch_id = ?
                """, String.class, jobs.findJob(gatingJob).orElseThrow().gatingBatchId())).isEqualTo("domain");

        assertThat(jdbc.queryForObject("SELECT count(*) FROM synthetic_query_registry WHERE domain_id = ?", Long.class,
                domainId)).isEqualTo(2);

        finishGating(buildId, 3);
        BuildView memory = builds.get(buildId);
        assertThat(memory.status()).isEqualTo("building_memory");
        completeJob(memory.steps().getLast().llmJobId(),
                objectMapper.createObjectNode().put("memory_entries_built", 3));

        ready(false);
        runner.advance(buildId);
        assertThat(builds.get(buildId).errorCode()).isEqualTo("not_ready");

        ready(true);
        approvals.retry(buildId);
        runner.advance(buildId);
        BuildView finished = builds.get(buildId);
        assertThat(finished.status()).isEqualTo("ready");
        assertThat(finished.steps()).extracting(step -> step.status()).containsOnly("completed");
        assertThat(finished.steps().getLast().result().path("memory_entries_built").asInt()).isEqualTo(3);

        // The next build is a larger one on the chunks that are left, and collects nothing again.
        UUID next = builds.start(domainId.toString(), "expansion", "tester").buildId();
        runner.advance(next);
        BuildView expansion = builds.get(next);
        assertThat(expansion.steps().getFirst().status()).isEqualTo("skipped");
        assertThat(expansion.approval().kind()).isEqualTo("expansion");
        assertThat(expansion.approval().chunkCount()).isEqualTo(1);
        assertThat(expansion.approval().previous().acceptedQueries()).isEqualTo(3);
    }

    @Test
    void keepsTheSearchRankOfARefusedQuestion() {
        UUID buildId = generatingBuild();
        LlmJobRow job = jobs.findJob(finishGeneration(buildId)).orElseThrow();
        String queryId = "other-" + buildId;
        jdbc.update("""
                INSERT INTO synthetic_queries_gated (gated_query_id, synthetic_query_id, gating_batch_id, gating_preset,
                    passed_retrieval_utility, final_decision, utility_score, rejected_stage, rejected_reason,
                    rejection_reasons, metadata)
                VALUES ('gated-' || ?, ?, ?, 'full_gating', FALSE, FALSE, 0, 'retrieval_utility', 'utility_failed',
                    '["utility_failed"]', '{"search_rank": {"target": 24, "same_document": 1, "searched": 50}}')
                """, queryId, queryId, job.gatingBatchId());

        // The backend writes the results of the pipeline again when the job has finished.
        gatingResults.syncGatingBatchResults(job.gatingBatchId(), insertExperimentRun());

        assertThat(jdbc.queryForObject("""
                SELECT rejected_reason || ' ' || (stage_payload_json #>> '{search_rank,target}')
                FROM synthetic_query_gating_result WHERE gating_batch_id = ? AND synthetic_query_id = ?
                """, String.class, job.gatingBatchId(), queryId)).isEqualTo("utility_failed 24");
    }

    @Test
    void stopsWhenNoQueryPassedAndDoesNotOfferARetry() {
        UUID buildId = generatingBuild();
        finishGeneration(buildId);
        finishGating(buildId, 0);

        BuildView failed = builds.get(buildId);
        assertThat(failed.errorCode()).isEqualTo("no_accepted_queries");
        assertThat(failed.canRetry()).isFalse();
        assertProblem("conflict", () -> approvals.retry(buildId));
    }

    @Test
    void continuesAFailedPaidStepWithoutANewJob() {
        UUID buildId = generatingBuild();
        UUID jobId = builds.get(buildId).steps().getLast().llmJobId();
        jobs.markJobFailed(jobId, "Traceback\nLlmRequestRejectedError: payment", objectMapper.createObjectNode()
                .put("failure_category", "llm_request_rejected"));
        runner.advance(buildId);
        BuildView failed = builds.get(buildId);
        assertThat(failed.failedStep()).isEqualTo("generating");
        assertThat(failed.errorCode()).isEqualTo("llm_request_rejected");

        BuildView retried = approvals.retry(buildId);
        assertThat(retried.status()).isEqualTo("generating");
        assertThat(retried.steps().getLast().llmJobId()).isEqualTo(jobId);
        assertThat(jobs.findJob(jobId).orElseThrow().jobStatus()).isEqualTo("queued");

        jobs.markJobFailed(jobId, "limit", objectMapper.createObjectNode()
                .put("failure_category", "llm_job_call_limit_reached"));
        runner.advance(buildId);
        assertThat(builds.get(buildId).canRetry()).isFalse();
    }

    @Test
    void cancelsAndLetsTheNextBuildReuseThePaidQueries() {
        UUID buildId = generatingBuild();
        LlmJobRow job = job(builds.get(buildId));
        String chunkId = insertQuery(job.generationBatchId());

        BuildView cancelled = builds.cancel(buildId);
        assertThat(cancelled.status()).isEqualTo("cancelled");
        assertThat(jobs.findJob(job.jobId()).orElseThrow().jobStatus()).isEqualTo("cancelled");
        assertThat(builds.cancel(buildId).status()).isEqualTo("cancelled");
        assertThat(queryCount(job.generationBatchId())).isEqualTo(1);

        UUID next = builds.start(domainId.toString(), "again", "tester").buildId();
        runner.advance(next);
        assertThat(jdbc.queryForObject("SELECT plan_json -> 'chunkIds' @> to_jsonb(?::text) FROM domain_build_approval WHERE build_id = ?",
                Boolean.class, chunkId, next)).isTrue();
        builds.cancel(next);
        assertThat(jdbc.queryForObject("SELECT status FROM domain_build_approval WHERE build_id = ?", String.class, next))
                .isEqualTo("cancelled");
    }

    @Test
    void cancelsARunningCollection() {
        UUID buildId = builds.start(domainId.toString(), "key", "mcp").buildId();
        runner.advance(buildId);

        builds.cancel(buildId);

        verify(pipeline).cancelRun(runId);
        runner.advance(buildId);
        assertThat(builds.get(buildId).status()).isEqualTo("cancelled");
    }

    @Test
    void usesResearchDocumentsAsTheyAreAndNeverCollectsThem() throws IOException {
        // The same source in the tracked settings makes it a research document.
        String sourceId = "site-" + domainId;
        Files.writeString(repoRoot.resolve("configs/app/sources/" + sourceId + ".yaml"), "source_id: " + sourceId + "\n");
        assertProblem("invalid_argument", () -> builds.start(domainId.toString(), "key", "tester"));

        finishCollection(3);
        UUID buildId = builds.start(domainId.toString(), "key", "tester").buildId();
        jdbc.update("DELETE FROM chunk_embeddings WHERE chunk_id LIKE '%' || ?", domainId.toString());
        runner.advance(buildId);
        assertThat(builds.get(buildId).status()).isEqualTo("failed");
        assertThat(builds.get(buildId).errorMessage()).contains("연구용 문서");

        jdbc.update("""
                INSERT INTO chunk_embeddings (chunk_id, embedding_model, embedding)
                SELECT chunk_id, 'intfloat/multilingual-e5-small', array_fill(0.1, ARRAY[384])::halfvec
                FROM corpus_chunks WHERE domain_id = ?
                """, domainId);
        approvals.retry(buildId);
        runner.advance(buildId);
        assertThat(builds.get(buildId).status()).isEqualTo("waiting_approval");
        assertThat(jobCount()).isZero();
        verify(pipeline, never()).startFullIngest(any());
    }

    @Test
    void leavesOutTheFoldersOfThePlan() {
        UUID buildId = waitingBuild();
        jdbc.update("UPDATE corpus_documents SET canonical_url = 'https://example.com/docs/reference/index.html' WHERE source_id = ?",
                "site-" + domainId);
        // A folder whose name only starts the same way stays.
        String other = "chk-0-" + domainId;
        jdbc.update("""
                INSERT INTO corpus_documents (document_id, source_id, product_name, canonical_url, title, raw_checksum,
                    cleaned_checksum, raw_text, cleaned_text, content_type, domain_id)
                VALUES (?, ?, 'site', 'https://example.com/docs/reference-guide/' || ?, 'Guide', 'a', 'a', 'x', 'x', 'html', ?)
                """, "guide-" + domainId, "site-" + domainId, domainId.toString(), domainId);
        jdbc.update("UPDATE corpus_chunks SET document_id = ? WHERE chunk_id = ?", "guide-" + domainId, other);

        BuildView changed = approvals.changePlan(buildId, exclude(" /docs/reference ", ""));
        assertThat(changed.approval().excludedPaths()).containsExactly("/docs/reference/");
        assertThat(changed.approval().maxChunkCount()).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                SELECT plan_json ->> 'chunkIds' FROM domain_build_approval WHERE build_id = ? AND status = 'pending'
                """, String.class, buildId)).isEqualTo("[\"" + other + "\"]");

        // Another change keeps the folders, and an empty list takes them away.
        assertThat(approvals.changePlan(buildId, new PlanChangeRequest(null, 1, null, null, null, null, null))
                .approval().excludedPaths()).containsExactly("/docs/reference/");
        assertProblem("invalid_argument", () -> approvals.changePlan(buildId, exclude("/docs/")));

        assertThat(approvals.changePlan(buildId, exclude()).approval().maxChunkCount()).isEqualTo(3);

        // The next build of the domain starts with the folders of the last finished one.
        approvals.approve(buildId, approvals.changePlan(buildId, exclude("/docs/reference/")).approval().planHash(), "tester");
        jdbc.update("UPDATE domain_build SET status = 'ready' WHERE build_id = ?", buildId);
        UUID next = builds.start(domainId.toString(), "expansion", "tester").buildId();
        runner.advance(next);
        assertThat(builds.get(next).approval().excludedPaths()).containsExactly("/docs/reference/");
    }

    @Test
    void takesChunksOfOldQuestionsOnlyWhenThePlanAsksForThem() throws IOException {
        UUID buildId = waitingBuild();
        // Made before builds existed, so its batch has no build.
        jdbc.update("""
                INSERT INTO synthetic_queries_raw_c (synthetic_query_id, chunk_id_source, answerability_type, query_text,
                    query_type, generation_strategy, prompt_template_version)
                VALUES ('old-' || ?::text, 'chk-0-' || ?::text, 'single', '예전 질의', 'standard', 'C', 'v4')
                """, domainId, domainId);
        assertThat(approvals.changePlan(buildId, exclude()).approval())
                .satisfies(plan -> assertThat(plan.redoOldQuestions()).isFalse())
                .satisfies(plan -> assertThat(plan.maxChunkCount()).isEqualTo(2));

        PlanChangeRequest redo = new PlanChangeRequest(3, null, null, null, null, null, true);
        BuildView changed = approvals.changePlan(buildId, redo);
        assertThat(changed.approval().redoOldQuestions()).isTrue();
        assertThat(changed.approval().chunkCount()).isEqualTo(3);

        approvals.approve(buildId, changed.approval().planHash(), "tester");
        UUID batchId = job(builds.get(buildId)).generationBatchId();
        LlmJobRow gating = jobs.findJob(finishGeneration(buildId)).orElseThrow();
        // The old question is neither in the memory nor in the comparison for duplicates.
        assertThat(experimentConfig(gating))
                .containsEntry("dedup_generation_batch_ids", List.of(batchId.toString()))
                .containsEntry("source_generation_batch_ids", List.of(batchId.toString()));
        assertThat(jdbc.queryForObject("SELECT query_text FROM synthetic_queries_raw_c WHERE synthetic_query_id = ?",
                String.class, "old-" + domainId)).isEqualTo("예전 질의");

        // Chunks with a question of a build are done, also with this option. The next build keeps the option.
        jdbc.update("UPDATE domain_build SET status = 'ready' WHERE build_id = ?", buildId);
        UUID next = builds.start(domainId.toString(), "expansion", "tester").buildId();
        runner.advance(next);
        assertThat(builds.get(next).approval().redoOldQuestions()).isTrue();
        assertThat(builds.get(next).approval().maxChunkCount()).isEqualTo(1);
    }

    @Test
    void refusesDomainsItCannotBuild() {
        UUID research = jdbc.queryForObject("SELECT domain_id FROM tech_doc_domain WHERE domain_key = 'spring'", UUID.class);
        jdbc.update("UPDATE tech_doc_domain SET primary_language = 'ko', source_language = 'en' WHERE domain_id = ?", research);
        assertProblem("invalid_argument", () -> builds.start(research.toString(), "key", "mcp"));

        jdbc.update("UPDATE tech_doc_domain SET source_language = 'ko' WHERE domain_id = ?", domainId);
        assertProblem("invalid_argument", () -> builds.start(domainId.toString(), "key", "mcp"));
        assertProblem("not_found", () -> builds.start("no-such-domain", "key", "mcp"));
        verify(pipeline, never()).startFullIngest(any());
    }

    private static PlanChangeRequest exclude(String... paths) {
        return new PlanChangeRequest(null, null, null, null, null, List.of(paths), null);
    }

    private UUID waitingBuild() {
        UUID buildId = builds.start(domainId.toString(), "key", "tester").buildId();
        runner.advance(buildId);
        finishCollection(3);
        runner.advance(buildId);
        return buildId;
    }

    /** Two of three chunks, two queries each. */
    private UUID generatingBuild() {
        UUID buildId = waitingBuild();
        approvals.approve(buildId, approvals.changePlan(buildId, TWO_CHUNKS).approval().planHash(), "tester");
        return buildId;
    }

    private void finishCollection(int chunks) {
        String documentId = "doc-" + domainId;
        jdbc.update("""
                INSERT INTO corpus_documents (document_id, source_id, product_name, canonical_url, title, raw_checksum,
                    cleaned_checksum, raw_text, cleaned_text, content_type, domain_id)
                VALUES (?, ?, 'site', 'https://example.com/' || gen_random_uuid(), 'Doc', 'a', 'a', 'x', 'x', 'html', ?)
                """, documentId, "site-" + domainId, domainId);
        for (int index = 0; index < chunks; index++) {
            String chunkId = "chk-" + index + "-" + domainId;
            jdbc.update("""
                    INSERT INTO corpus_chunks (chunk_id, document_id, chunk_index_in_document, chunk_index_in_section,
                        section_path_text, chunk_text, char_len, token_len, product_name, content_checksum, import_run_id, domain_id)
                    VALUES (?, ?, ?, 0, 'Doc', 'How to declare a path parameter.', 32, 6, 'site', 'a', ?, ?)
                    """, chunkId, documentId, index, runId, domainId);
            jdbc.update("""
                    INSERT INTO chunk_embeddings (chunk_id, embedding_model, embedding)
                    SELECT ?, 'intfloat/multilingual-e5-small', array_fill(0.1, ARRAY[384])::halfvec
                    """, chunkId);
        }
        jdbc.update("UPDATE corpus_runs SET run_status = 'success' WHERE run_id = ?", runId);
    }

    private Map<String, Object> experimentConfig(LlmJobRow job) throws IOException {
        return new Yaml().load(
                Files.readString(repoRoot.resolve("configs/experiments/" + job.experimentName() + ".yaml")));
    }

    private UUID finishGeneration(UUID buildId) {
        LlmJobRow job = job(builds.get(buildId));
        insertQuery(job.generationBatchId());
        UUID experimentRunId = insertExperimentRun();
        jdbc.update("""
                UPDATE synthetic_query_generation_batch SET status = 'completed', source_generation_run_id = ?,
                    total_generated_count = 4 WHERE batch_id = ?
                """, experimentRunId, job.generationBatchId());
        // The second chunk of the plan, so that only one chunk is left for the next build.
        jdbc.update("""
                INSERT INTO synthetic_queries_raw_c (synthetic_query_id, generation_batch_id, chunk_id_source,
                    answerability_type, query_text, query_type, generation_strategy)
                SELECT 'other-' || ?::text, ?, chunk_id, 'single', '질의', 'standard', 'C'
                FROM (SELECT plan_json -> 'chunkIds' ->> 1 AS chunk_id FROM domain_build_approval
                      WHERE build_id = ? AND status = 'approved') plan
                """, buildId, job.generationBatchId(), buildId);
        completeJob(job.jobId(), objectMapper.createObjectNode().put("generated_queries", 4));
        runner.advance(buildId);
        return builds.get(buildId).steps().getLast().llmJobId();
    }

    private void finishGating(UUID buildId, int accepted) {
        LlmJobRow job = job(builds.get(buildId));
        jdbc.update("""
                UPDATE quality_gating_batch SET status = 'completed', source_gating_run_id = ?, processed_count = 4,
                    accepted_count = ? WHERE gating_batch_id = ?
                """, insertExperimentRun(), accepted, job.gatingBatchId());
        completeJob(job.jobId(), objectMapper.createObjectNode()
                .put("processed_queries", 4).put("accepted_queries", accepted));
        runner.advance(buildId);
    }

    private String insertQuery(UUID batchId) {
        return jdbc.queryForObject("""
                INSERT INTO synthetic_queries_raw_c (synthetic_query_id, generation_batch_id, chunk_id_source,
                    answerability_type, query_text, query_type, generation_strategy)
                SELECT 'query-' || ?::text, ?, plan_json -> 'chunkIds' ->> 0, 'single', '질의', 'standard', 'C'
                FROM domain_build_approval a JOIN domain_build b ON b.build_id = a.build_id
                WHERE b.generation_batch_id = ? AND a.status = 'approved'
                RETURNING chunk_id_source
                """, String.class, batchId, batchId, batchId);
    }

    private void completeJob(UUID jobId, ObjectNode result) {
        jdbc.update("UPDATE llm_job SET job_status = 'running' WHERE job_id = ?", jobId);
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> jobs.markJobCompleted(jobId, result));
    }

    private void ready(boolean ready) {
        ChatDomainReadinessResponse response = mock(ChatDomainReadinessResponse.class);
        when(response.readyForRewrite()).thenReturn(ready);
        when(response.blockingReasons()).thenReturn(ready ? List.of() : List.of("no memory"));
        when(readiness.evaluateReadiness(any())).thenReturn(response);
    }

    private LlmJobRow job(BuildView build) {
        return jobs.findJob(build.steps().getLast().llmJobId()).orElseThrow();
    }

    private UUID insertRun(String status) {
        return jdbc.queryForObject("""
                INSERT INTO corpus_runs (run_type, run_status, trigger_type) VALUES ('full_ingest', ?, 'manual') RETURNING run_id
                """, UUID.class, status);
    }

    private UUID insertExperimentRun() {
        return jdbc.queryForObject("""
                INSERT INTO experiment_runs (run_label, status) VALUES ('test', 'completed') RETURNING experiment_run_id
                """, UUID.class);
    }

    private long jobCount() {
        return jdbc.queryForObject("""
                SELECT count(*) FROM llm_job j JOIN synthetic_query_generation_batch b ON b.batch_id = j.generation_batch_id
                WHERE b.domain_id = ?
                """, Long.class, domainId);
    }

    private long queryCount(UUID batchId) {
        return jdbc.queryForObject("SELECT count(*) FROM synthetic_queries_raw_c WHERE generation_batch_id = ?",
                Long.class, batchId);
    }

    private static void assertProblem(String code, org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(AnalysisException.class,
                exception -> assertThat(exception.code().value()).isEqualTo(code));
    }

    private static void copyProjectFiles() throws IOException {
        Path project = Path.of("..").toAbsolutePath().normalize();
        Files.createDirectories(repoRoot.resolve("pipeline"));
        Files.writeString(repoRoot.resolve("pipeline/cli.py"), "");
        // Without this file the real project would be used as the root.
        Files.createDirectories(repoRoot.resolve("backend"));
        Files.writeString(repoRoot.resolve("backend/settings.gradle"), "");
        for (String directory : List.of("configs/prompts", "configs/app")) {
            try (Stream<Path> files = Files.walk(project.resolve(directory))) {
                for (Path file : files.filter(Files::isRegularFile).toList()) {
                    Path target = repoRoot.resolve(project.relativize(file).toString());
                    if (!Files.exists(target)) {
                        Files.createDirectories(target.getParent());
                        Files.copy(file, target);
                    }
                }
            }
        }
    }
}
