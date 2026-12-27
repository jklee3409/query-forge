package io.queryforge.backend.agent.analysis.repository;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.RewriteModel;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.StoredExperiment;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.StoredQueryResult;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static io.queryforge.backend.admin.console.persistence.support.ConsoleJdbc.readInstant;
import static io.queryforge.backend.admin.console.persistence.support.ConsoleJdbc.readJson;
import static io.queryforge.backend.admin.console.persistence.support.ConsoleJdbc.readUuid;

@Repository
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ExperimentReadRepository {

    private static final String SELECT_EXPERIMENT = """
            SELECT r.rag_test_run_id,
                   r.run_label,
                   r.status,
                   r.domain_id,
                   r.dataset_id,
                   d.dataset_name,
                   r.generation_method_codes::text AS generation_method_codes,
                   r.gating_preset,
                   r.created_at,
                   r.finished_at,
                   c.config_json::text AS config_json,
                   jsonb_build_object('retrieval', r.metrics_json->'retrieval')::text AS metrics_json
            FROM rag_test_run r
            LEFT JOIN eval_dataset d ON d.dataset_id = r.dataset_id
            LEFT JOIN rag_test_run_config c ON c.rag_test_run_id = r.rag_test_run_id
            """;

    private static final String LIST_FILTER = """
            WHERE (CAST(:domainId AS uuid) IS NULL OR r.domain_id = CAST(:domainId AS uuid))
              AND (CAST(:datasetId AS uuid) IS NULL OR r.dataset_id = CAST(:datasetId AS uuid))
            """;

    private final NamedParameterJdbcTemplate jdbcTemplate;

    private final ObjectMapper objectMapper;

    public List<StoredExperiment> findExperiments(UUID domainId, UUID datasetId, int limit) {
        return jdbcTemplate.query(
                SELECT_EXPERIMENT + LIST_FILTER + "ORDER BY r.created_at DESC, r.rag_test_run_id LIMIT :limit",
                filter(domainId, datasetId).addValue("limit", limit),
                (rs, rowNum) -> mapExperiment(rs)
        );
    }

    public int countExperiments(UUID domainId, UUID datasetId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM rag_test_run r " + LIST_FILTER,
                filter(domainId, datasetId),
                Integer.class
        );
        return count == null ? 0 : count;
    }

    public Optional<StoredExperiment> findExperiment(UUID runId) {
        return jdbcTemplate.query(
                SELECT_EXPERIMENT + "WHERE r.rag_test_run_id = :runId",
                new MapSqlParameterSource("runId", runId),
                (rs, rowNum) -> mapExperiment(rs)
        ).stream().findFirst();
    }

    /** Every stored mode of every query, with the expected chunks taken from the evaluation sample. */
    public List<StoredQueryResult> findQueryResults(UUID runId) {
        String sql = """
                SELECT d.sample_id,
                       d.raw_query,
                       d.rewrite_query,
                       d.rewrite_applied,
                       d.metric_contribution::text AS metric_contribution,
                       s.expected_chunk_ids::text AS expected_chunk_ids,
                       COALESCE(d.raw_query IN (s.user_query_ko, s.user_query_en), FALSE) AS query_is_current,
                       (
                           SELECT jsonb_agg(item.value->>'chunk_id' ORDER BY item.position)
                           FROM jsonb_array_elements(d.retrieved_chunks) WITH ORDINALITY AS item(value, position)
                       )::text AS retrieved_chunk_ids
                FROM rag_test_result_detail d
                LEFT JOIN eval_samples s ON s.sample_id = d.sample_id
                WHERE d.rag_test_run_id = :runId
                  AND d.sample_id IS NOT NULL
                ORDER BY d.sample_id, d.created_at, d.detail_id
                """;
        return jdbcTemplate.query(
                sql,
                new MapSqlParameterSource("runId", runId),
                (rs, rowNum) -> mapQueryResult(rs)
        );
    }

    private MapSqlParameterSource filter(UUID domainId, UUID datasetId) {
        return new MapSqlParameterSource()
                .addValue("domainId", domainId)
                .addValue("datasetId", datasetId);
    }

    private StoredExperiment mapExperiment(ResultSet rs) throws SQLException {
        return new StoredExperiment(
                readUuid(rs, "rag_test_run_id"),
                rs.getString("run_label"),
                rs.getString("status"),
                readUuid(rs, "domain_id"),
                readUuid(rs, "dataset_id"),
                rs.getString("dataset_name"),
                readJson(objectMapper, rs, "generation_method_codes"),
                rs.getString("gating_preset"),
                readInstant(rs, "created_at"),
                readInstant(rs, "finished_at"),
                readJson(objectMapper, rs, "config_json"),
                readJson(objectMapper, rs, "metrics_json")
        );
    }

    private StoredQueryResult mapQueryResult(ResultSet rs) throws SQLException {
        JsonNode metrics = readJson(objectMapper, rs, "metric_contribution");
        String mode = metrics.path("mode").asText("");
        boolean rewriteApplied = rs.getBoolean("rewrite_applied");
        double mrr = metrics.path("mode_mrr").asDouble(0.0);
        return new StoredQueryResult(
                rs.getString("sample_id"),
                mode,
                rs.getString("raw_query"),
                rs.getString("rewrite_query"),
                rewriteApplied,
                !rewriteApplied && rewriteFailed(metrics, mode),
                metrics.path("mode_ndcg").asDouble(0.0),
                mrr,
                rank(metrics, mrr),
                nullableDouble(metrics.get("raw_ndcg")),
                nullableDouble(metrics.get("raw_mrr")),
                rewriteModel(metrics.path("rewrite_generation")),
                rs.getBoolean("query_is_current"),
                texts(readJson(objectMapper, rs, "expected_chunk_ids")),
                texts(readJson(objectMapper, rs, "retrieved_chunk_ids"))
        );
    }

    /** Under the official policy a rewrite that was never attempted is recorded as neither attempted nor succeeded. */
    private boolean rewriteFailed(JsonNode metrics, String mode) {
        if (metrics.path("rewrite_llm_succeeded").asBoolean(false)) {
            return false;
        }
        return metrics.path("rewrite_llm_attempted").asBoolean(false)
                || (metrics.path("eval_policy_version").asInt() == 2 && !"raw_only".equals(mode));
    }

    /** Older runs have no stored rank. MRR@10 is the reciprocal of the same rank, so it can be recovered. */
    private Integer rank(JsonNode metrics, double mrr) {
        if (metrics.has("final_rank")) {
            return metrics.path("final_rank").isNumber() ? metrics.path("final_rank").intValue() : null;
        }
        return mrr > 0.0 ? (int) Math.round(1.0 / mrr) : null;
    }

    private RewriteModel rewriteModel(JsonNode generation) {
        if (!generation.path("attempted").asBoolean(false) || !generation.hasNonNull("model")) {
            return null;
        }
        return new RewriteModel(
                generation.path("provider").textValue(),
                generation.path("model").textValue(),
                generation.path("transport").textValue()
        );
    }

    private Double nullableDouble(JsonNode node) {
        return node != null && node.isNumber() ? node.doubleValue() : null;
    }

    private List<String> texts(JsonNode array) {
        List<String> values = new ArrayList<>();
        if (array.isArray()) {
            array.forEach(value -> {
                if (value.isTextual()) {
                    values.add(value.textValue());
                }
            });
        }
        return values;
    }
}
