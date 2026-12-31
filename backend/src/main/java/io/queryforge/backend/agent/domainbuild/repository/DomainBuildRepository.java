package io.queryforge.backend.agent.domainbuild.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.queryforge.backend.agent.domainbuild.model.BuildApproval;
import io.queryforge.backend.agent.domainbuild.model.BuildPlan;
import io.queryforge.backend.agent.domainbuild.model.BuildStep;
import io.queryforge.backend.agent.domainbuild.model.DomainBuild;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static io.queryforge.backend.admin.console.persistence.support.ConsoleJdbc.readInstant;
import static io.queryforge.backend.admin.console.persistence.support.ConsoleJdbc.readJson;
import static io.queryforge.backend.admin.console.persistence.support.ConsoleJdbc.readUuid;

@Repository
@RequiredArgsConstructor
public class DomainBuildRepository {

    private static final String SELECT_BUILD = """
            SELECT build_id, domain_id, request_key, status, failed_step, error_code, error_message,
                   generation_batch_id, gating_batch_id, created_by, created_at, updated_at, finished_at
            FROM domain_build
            """;
    private static final String ACTIVE = " status NOT IN ('ready', 'failed', 'cancelled', 'expired') ";

    private final NamedParameterJdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    /** Two starts for one domain run one after the other, so the second finds the build of the first. */
    public void lockDomain(UUID domainId) {
        jdbcTemplate.query("SELECT 1 FROM tech_doc_domain WHERE domain_id = :domainId FOR NO KEY UPDATE",
                Map.of("domainId", domainId), rows -> {
                });
    }

    public UUID insertBuild(UUID domainId, String requestKey, String createdBy) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO domain_build (domain_id, request_key, created_by)
                VALUES (:domainId, :requestKey, :createdBy)
                RETURNING build_id
                """, Map.of("domainId", domainId, "requestKey", requestKey, "createdBy", createdBy), UUID.class);
    }

    public Optional<DomainBuild> findBuild(UUID buildId) {
        return one(SELECT_BUILD + "WHERE build_id = :buildId", Map.of("buildId", buildId));
    }

    /** Held until the transaction ends. Every change of a build starts with this. */
    public Optional<DomainBuild> lockBuild(UUID buildId) {
        return one(SELECT_BUILD + "WHERE build_id = :buildId FOR UPDATE", Map.of("buildId", buildId));
    }

    public Optional<DomainBuild> findByRequestKey(UUID domainId, String requestKey) {
        return one(SELECT_BUILD + "WHERE domain_id = :domainId AND request_key = :requestKey",
                Map.of("domainId", domainId, "requestKey", requestKey));
    }

    public Optional<DomainBuild> findActive(UUID domainId) {
        return one(SELECT_BUILD + "WHERE domain_id = :domainId AND" + ACTIVE, Map.of("domainId", domainId));
    }

    public Optional<DomainBuild> findLastReady(UUID domainId) {
        return one(SELECT_BUILD + """
                WHERE domain_id = :domainId AND status = 'ready'
                ORDER BY created_at DESC LIMIT 1
                """, Map.of("domainId", domainId));
    }

    public List<DomainBuild> findBuilds(UUID domainId, int limit) {
        return jdbcTemplate.query(SELECT_BUILD + "WHERE domain_id = :domainId ORDER BY created_at DESC LIMIT :limit",
                Map.of("domainId", domainId, "limit", limit), (rs, row) -> build(rs));
    }

    public List<UUID> findActiveBuildIds() {
        return jdbcTemplate.queryForList(
                "SELECT build_id FROM domain_build WHERE" + ACTIVE + "ORDER BY created_at LIMIT 50", Map.of(), UUID.class);
    }

    public void updateStatus(UUID buildId, String status) {
        jdbcTemplate.update("""
                UPDATE domain_build
                SET status = :status,
                    failed_step = NULL,
                    error_code = NULL,
                    error_message = NULL,
                    finished_at = CASE WHEN :status IN ('ready', 'cancelled', 'expired') THEN NOW() END,
                    updated_at = NOW()
                WHERE build_id = :buildId
                """, Map.of("buildId", buildId, "status", status));
    }

    public void markFailed(UUID buildId, String failedStep, String errorCode, String errorMessage) {
        jdbcTemplate.update("""
                UPDATE domain_build
                SET status = 'failed',
                    failed_step = :failedStep,
                    error_code = :errorCode,
                    error_message = :errorMessage,
                    finished_at = NOW(),
                    updated_at = NOW()
                WHERE build_id = :buildId
                """, new MapSqlParameterSource("buildId", buildId)
                .addValue("failedStep", failedStep)
                .addValue("errorCode", errorCode)
                .addValue("errorMessage", errorMessage));
    }

    public void updateGenerationBatch(UUID buildId, UUID batchId) {
        jdbcTemplate.update("UPDATE domain_build SET generation_batch_id = :batchId WHERE build_id = :buildId",
                Map.of("buildId", buildId, "batchId", batchId));
    }

    public void updateGatingBatch(UUID buildId, UUID batchId) {
        jdbcTemplate.update("UPDATE domain_build SET gating_batch_id = :batchId WHERE build_id = :buildId",
                Map.of("buildId", buildId, "batchId", batchId));
    }

    public void startStep(UUID buildId, String name, UUID pipelineRunId, UUID llmJobId) {
        jdbcTemplate.update("""
                INSERT INTO domain_build_step (build_id, step_name, status, pipeline_run_id, llm_job_id)
                VALUES (:buildId, :name, 'running', :pipelineRunId, :llmJobId)
                ON CONFLICT (build_id, step_name) DO UPDATE
                SET status = 'running',
                    pipeline_run_id = EXCLUDED.pipeline_run_id,
                    llm_job_id = EXCLUDED.llm_job_id,
                    result_json = '{}'::jsonb,
                    error_message = NULL,
                    started_at = NOW(),
                    finished_at = NULL
                """, new MapSqlParameterSource("buildId", buildId)
                .addValue("name", name)
                .addValue("pipelineRunId", pipelineRunId)
                .addValue("llmJobId", llmJobId));
    }

    public void skipStep(UUID buildId, String name) {
        startStep(buildId, name, null, null);
        finishStep(buildId, name, "skipped", objectMapper.createObjectNode(), null);
    }

    public void finishStep(UUID buildId, String name, String status, JsonNode result, String errorMessage) {
        jdbcTemplate.update("""
                UPDATE domain_build_step
                SET status = :status,
                    result_json = CAST(:result AS JSONB),
                    error_message = :errorMessage,
                    finished_at = NOW()
                WHERE build_id = :buildId AND step_name = :name
                """, new MapSqlParameterSource("buildId", buildId)
                .addValue("name", name)
                .addValue("status", status)
                .addValue("result", result.toString())
                .addValue("errorMessage", errorMessage));
    }

    public List<BuildStep> findSteps(UUID buildId) {
        return jdbcTemplate.query("""
                SELECT step_name, status, pipeline_run_id, llm_job_id, result_json::text AS result_json, error_message,
                       started_at, finished_at
                FROM domain_build_step
                WHERE build_id = :buildId
                ORDER BY array_position(ARRAY['collecting', 'generating', 'gating', 'building_memory'], step_name::text)
                """, Map.of("buildId", buildId), (rs, row) -> new BuildStep(
                rs.getString("step_name"),
                rs.getString("status"),
                readUuid(rs, "pipeline_run_id"),
                readUuid(rs, "llm_job_id"),
                readJson(objectMapper, rs, "result_json"),
                rs.getString("error_message"),
                readInstant(rs, "started_at"),
                readInstant(rs, "finished_at")));
    }

    public Optional<BuildStep> findStep(UUID buildId, String name) {
        return findSteps(buildId).stream().filter(step -> step.name().equals(name)).findFirst();
    }

    public void insertApproval(UUID buildId, String planJson, String planHash, Instant expiresAt) {
        jdbcTemplate.update("""
                INSERT INTO domain_build_approval (build_id, plan_json, plan_hash, expires_at)
                VALUES (:buildId, CAST(:plan AS JSONB), :hash, :expiresAt)
                """, new MapSqlParameterSource("buildId", buildId)
                .addValue("plan", planJson)
                .addValue("hash", planHash)
                .addValue("expiresAt", Timestamp.from(expiresAt)));
    }

    public Optional<BuildApproval> findLatestApproval(UUID buildId) {
        return jdbcTemplate.query("""
                SELECT approval_id, status, plan_json::text AS plan_json, plan_hash, expires_at, decided_by, decided_at
                FROM domain_build_approval
                WHERE build_id = :buildId
                ORDER BY status = 'pending' DESC, created_at DESC
                LIMIT 1
                """, Map.of("buildId", buildId), (rs, row) -> new BuildApproval(
                readUuid(rs, "approval_id"),
                rs.getString("status"),
                plan(rs.getString("plan_json")),
                rs.getString("plan_hash"),
                readInstant(rs, "expires_at"),
                rs.getString("decided_by"),
                readInstant(rs, "decided_at"))).stream().findFirst();
    }

    /** Does nothing when no approval is pending. */
    public void closePendingApproval(UUID buildId, String status, String decidedBy) {
        jdbcTemplate.update("""
                UPDATE domain_build_approval
                SET status = :status, decided_by = :decidedBy, decided_at = NOW()
                WHERE build_id = :buildId AND status = 'pending'
                """, new MapSqlParameterSource("buildId", buildId)
                .addValue("status", status)
                .addValue("decidedBy", decidedBy));
    }

    /**
     * Chunks without queries of the strategy. Queries of a build that did not finish do not count, so the next build
     * picks the same chunks and reuses what was already paid for.
     */
    public List<ChunkSize> findUnusedChunks(
            UUID domainId, List<String> sourceIds, String strategy, List<String> excludedPaths,
            boolean redoOldQuestions, int limit) {
        return jdbcTemplate.query("""
                SELECT c.chunk_id, octet_length(c.chunk_text) AS bytes
                FROM corpus_chunks c
                JOIN corpus_documents d ON d.document_id = c.document_id
                WHERE c.domain_id = :domainId
                  AND d.source_id IN (:sourceIds)
                  AND d.is_active
                  AND NOT EXISTS (
                      SELECT 1
                      FROM synthetic_queries_raw_all q
                      LEFT JOIN domain_build b
                        ON b.generation_batch_id = q.generation_batch_id
                       AND b.status IN ('failed', 'cancelled', 'expired')
                      WHERE q.chunk_id_source = c.chunk_id
                        AND q.generation_strategy = :strategy
                        AND b.build_id IS NULL
                        AND (NOT :redoOldQuestions OR EXISTS (
                            SELECT 1 FROM domain_build made WHERE made.generation_batch_id = q.generation_batch_id
                        ))
                  )
                  AND NOT EXISTS (
                      SELECT 1
                      FROM unnest(string_to_array(:excludedPaths, chr(10))) AS excluded(path)
                      WHERE starts_with(regexp_replace(d.canonical_url, '^[a-z]+://[^/]+', '') || '/', excluded.path)
                  )
                ORDER BY md5(c.chunk_id)
                LIMIT :limit
                """, Map.of("domainId", domainId, "sourceIds", sourceIds, "strategy", strategy,
                        "excludedPaths", String.join("\n", excludedPaths), "redoOldQuestions", redoOldQuestions,
                        "limit", limit),
                (rs, row) -> new ChunkSize(rs.getString("chunk_id"), rs.getInt("bytes")));
    }

    /** The questions of the domain that were made by builds. Older ones have batches without a build. */
    public List<UUID> findGenerationBatchIds(UUID domainId) {
        return jdbcTemplate.queryForList("""
                SELECT generation_batch_id
                FROM domain_build
                WHERE domain_id = :domainId
                  AND generation_batch_id IS NOT NULL
                ORDER BY created_at
                """, Map.of("domainId", domainId), UUID.class);
    }

    /** @param path a folder of the document URLs, starting and ending with a slash */
    public boolean hasDocumentsUnder(UUID domainId, String path) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject("""
                SELECT EXISTS (
                    SELECT 1
                    FROM corpus_documents d
                    JOIN corpus_chunks c ON c.document_id = d.document_id
                    WHERE c.domain_id = :domainId
                      AND d.is_active
                      AND starts_with(regexp_replace(d.canonical_url, '^[a-z]+://[^/]+', '') || '/', :path)
                )
                """, Map.of("domainId", domainId, "path", path), Boolean.class));
    }

    public JobUsage findJobUsage(UUID llmJobId) {
        return jdbcTemplate.queryForObject("""
                SELECT COALESCE(SUM(call_count), 0) AS calls, COALESCE(SUM(cost_usd), 0) AS cost
                FROM llm_usage
                WHERE llm_job_id = :jobId
                """, Map.of("jobId", llmJobId), (rs, row) -> new JobUsage(rs.getInt("calls"), rs.getBigDecimal("cost")));
    }

    private Optional<DomainBuild> one(String sql, Map<String, ?> parameters) {
        return jdbcTemplate.query(sql, parameters, (rs, row) -> build(rs)).stream().findFirst();
    }

    private DomainBuild build(ResultSet rs) throws SQLException {
        return new DomainBuild(
                readUuid(rs, "build_id"),
                readUuid(rs, "domain_id"),
                rs.getString("request_key"),
                rs.getString("status"),
                rs.getString("failed_step"),
                rs.getString("error_code"),
                rs.getString("error_message"),
                readUuid(rs, "generation_batch_id"),
                readUuid(rs, "gating_batch_id"),
                rs.getString("created_by"),
                readInstant(rs, "created_at"),
                readInstant(rs, "updated_at"),
                readInstant(rs, "finished_at"));
    }

    private BuildPlan plan(String json) {
        try {
            return objectMapper.readValue(json, BuildPlan.class);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("stored build plan could not be read", exception);
        }
    }

    public record ChunkSize(String chunkId, int bytes) {
    }

    public record JobUsage(int calls, BigDecimal costUsd) {
    }
}
