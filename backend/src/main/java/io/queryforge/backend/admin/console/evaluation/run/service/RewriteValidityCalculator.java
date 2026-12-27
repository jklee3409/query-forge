package io.queryforge.backend.admin.console.evaluation.run.service;

import com.fasterxml.jackson.databind.JsonNode;
import io.queryforge.backend.admin.console.evaluation.run.dto.RagTestDtos.RewriteValidity;

/** Reads the stored retrieval summary, so runs that finished earlier are covered without a migration. */
public final class RewriteValidityCalculator {

    private RewriteValidityCalculator() {
    }

    public static RewriteValidity calculate(JsonNode metricsJson) {
        if (metricsJson == null) {
            return withoutCounts("unknown");
        }
        JsonNode retrieval = metricsJson.path("retrieval");
        if (rawOnly(retrieval.path("active_modes"))) {
            return withoutCounts("not_applicable");
        }
        // Runs outside the official policy record every rewrite call as a success.
        if (!retrieval.path("eval_policy_version").isInt()
                || !retrieval.path("rewrite_llm_attempted_count").isInt()
                || !retrieval.path("rewrite_llm_success_count").isInt()
                || !retrieval.path("rewrite_llm_failure_count").isInt()
                || !retrieval.path("rewrite_llm_unavailable_count").isInt()) {
            return withoutCounts("unknown");
        }
        int unattempted = retrieval.path("rewrite_llm_unavailable_count").intValue();
        int target = retrieval.path("rewrite_llm_attempted_count").intValue() + unattempted;
        if (target == 0) {
            return withoutCounts("unknown");
        }
        int failed = retrieval.path("rewrite_llm_failure_count").intValue();
        return new RewriteValidity(
                failed + unattempted > 0 ? "degraded" : "clean",
                target, retrieval.path("rewrite_llm_success_count").intValue(), failed, unattempted
        );
    }

    private static boolean rawOnly(JsonNode activeModes) {
        for (JsonNode mode : activeModes) {
            if (!"raw_only".equals(mode.asText())) {
                return false;
            }
        }
        return activeModes.isArray() && !activeModes.isEmpty();
    }

    private static RewriteValidity withoutCounts(String status) {
        return new RewriteValidity(status, null, null, null, null);
    }
}
