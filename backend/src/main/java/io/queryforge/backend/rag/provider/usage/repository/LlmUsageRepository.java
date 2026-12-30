package io.queryforge.backend.rag.provider.usage.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.ZoneId;
import java.util.Map;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
public class LlmUsageRepository {

    private final NamedParameterJdbcTemplate jdbcTemplate;

    /** Held until the transaction ends. The pipeline takes the same lock before it adds up today's cost. */
    public void lock() {
        jdbcTemplate.query("SELECT pg_advisory_xact_lock(hashtext('llm_usage'))", Map.of(), rows -> {
        });
    }

    public BigDecimal costToday(ZoneId timezone) {
        return jdbcTemplate.queryForObject("""
                SELECT COALESCE(SUM(cost_usd), 0)
                FROM llm_usage
                WHERE created_at >= date_trunc('day', NOW(), :timezone)
                """, Map.of("timezone", timezone.getId()), BigDecimal.class);
    }

    public UUID insertReserved(
            String purpose, String provider, String model, long inputTokens, long outputTokens, BigDecimal cost
    ) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO llm_usage (purpose, provider, model, status, input_tokens, output_tokens, cost_usd)
                VALUES (:purpose, :provider, :model, 'reserved', :inputTokens, :outputTokens, :cost)
                RETURNING llm_usage_id
                """, call(purpose, provider, model)
                .addValue("inputTokens", inputTokens)
                .addValue("outputTokens", outputTokens)
                .addValue("cost", cost), UUID.class);
    }

    public void insertBlocked(String purpose, String provider, String model, String reason) {
        jdbcTemplate.update("""
                INSERT INTO llm_usage (purpose, provider, model, status, call_count, block_reason, settled_at)
                VALUES (:purpose, :provider, :model, 'blocked', 0, :reason, NOW())
                """, call(purpose, provider, model).addValue("reason", reason));
    }

    public void settle(
            UUID usageId, String status, Integer httpStatus, long inputTokens, long outputTokens, BigDecimal cost
    ) {
        jdbcTemplate.update("""
                UPDATE llm_usage
                SET status = :status,
                    http_status = :httpStatus,
                    input_tokens = :inputTokens,
                    output_tokens = :outputTokens,
                    estimated = FALSE,
                    cost_usd = :cost,
                    settled_at = NOW()
                WHERE llm_usage_id = :usageId
                """, new MapSqlParameterSource("usageId", usageId)
                .addValue("status", status)
                .addValue("httpStatus", httpStatus)
                .addValue("inputTokens", inputTokens)
                .addValue("outputTokens", outputTokens)
                .addValue("cost", cost));
    }

    /** Keeps the reserved tokens and cost as the estimate. */
    public void settleWithEstimate(UUID usageId, String status) {
        jdbcTemplate.update("""
                UPDATE llm_usage
                SET status = :status, settled_at = NOW()
                WHERE llm_usage_id = :usageId
                """, Map.of("usageId", usageId, "status", status));
    }

    private MapSqlParameterSource call(String purpose, String provider, String model) {
        return new MapSqlParameterSource("purpose", purpose)
                .addValue("provider", provider)
                .addValue("model", model);
    }
}
