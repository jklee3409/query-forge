package io.queryforge.backend.agent.analysis.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.Page;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.SettingChange;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.SettingComparison;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Finds which settings differ between two stored run configurations and how many research variables they touch. */
final class SettingComparator {

    private static final String SNAPSHOT = "snapshot";
    private static final String STAGE_CUTOFF = "stage_cutoff";
    private static final String GENERATION_STRATEGY = "generation_strategy";
    private static final String GATING = "gating";

    /** Names, generated identifiers and labels. They differ between any two runs. */
    private static final Set<String> IDENTITY_KEYS = Set.of(
            "experiment_key", "run_name", "description", "category", "dataset_id", "domain_id",
            "java_backend_domain_id"
    );

    /** Differences worth showing that do not change the result of a single mode. */
    private static final Set<String> UNCOUNTED_KEYS = Set.of(
            "llm_rpm", "llm_tpm", "llm_rpd", "llm_batch_size", "retrieval_modes",
            "dense_embedding_device", "dense_embedding_batch_size"
    );

    private static final Map<String, String> VARIABLES = Map.ofEntries(
            Map.entry("snapshot_id", SNAPSHOT),
            Map.entry("source_gating_batch_id", SNAPSHOT),
            Map.entry("source_gating_run_id", SNAPSHOT),
            Map.entry("generation_strategy", GENERATION_STRATEGY),
            Map.entry("memory_generation_strategies", GENERATION_STRATEGY),
            Map.entry("source_generation_strategies", GENERATION_STRATEGY),
            Map.entry("gating_applied", GATING),
            Map.entry("gating_preset", GATING),
            Map.entry("gating_weights", GATING),
            Map.entry("utility_threshold", GATING),
            Map.entry("final_score_threshold", GATING),
            Map.entry("retrieval_utility_weights", GATING),
            Map.entry("enable_rule_filter", GATING),
            Map.entry("enable_llm_self_eval", GATING),
            Map.entry("enable_retrieval_utility", GATING),
            Map.entry("enable_diversity", GATING),
            Map.entry("enable_anti_copy", GATING),
            Map.entry("stage_cutoff_enabled", STAGE_CUTOFF),
            Map.entry("stage_cutoff_level", STAGE_CUTOFF),
            Map.entry("stage_cutoff_source_gating_batch_id", STAGE_CUTOFF),
            Map.entry("retriever_mode", "retriever_mode"),
            Map.entry("retriever_fusion_weights", "retriever_mode"),
            Map.entry("dense_embedding_required", "retriever_mode"),
            Map.entry("rewrite_enabled", "rewrite_mode"),
            Map.entry("selective_rewrite", "rewrite_mode"),
            Map.entry("eval_policy_version", "eval_policy"),
            Map.entry("run_discipline", "eval_policy"),
            Map.entry("retrieval_eval_backend", "eval_policy"),
            Map.entry("query_language", "query_language"),
            Map.entry("query_language_profile", "query_language"),
            Map.entry("eval_query_language", "query_language"),
            Map.entry("enable_code_mixed", "query_language"),
            Map.entry("rewrite_prompt_profile", "query_language")
    );

    private SettingComparator() {
    }

    static SettingComparison compare(JsonNode base, JsonNode target) {
        Map<String, JsonNode> baseSettings = settings(base);
        Map<String, JsonNode> targetSettings = settings(target);
        Set<String> keys = new TreeSet<>(baseSettings.keySet());
        keys.addAll(targetSettings.keySet());

        // The level and the source batch are recorded only while the cutoff is on.
        boolean cutoffSwitched = !same(baseSettings.get("stage_cutoff_enabled"), targetSettings.get("stage_cutoff_enabled"));

        List<SettingChange> changes = new ArrayList<>();
        List<String> recordedOnce = new ArrayList<>();
        Set<String> variables = new LinkedHashSet<>();
        for (String key : keys) {
            JsonNode before = baseSettings.get(key);
            JsonNode after = targetSettings.get(key);
            if (same(before, after)) {
                continue;
            }
            String variable = variable(key);
            if ((before == null || after == null) && !(cutoffSwitched && STAGE_CUTOFF.equals(variable))) {
                recordedOnce.add(key);
                continue;
            }
            if ("stage_cutoff_source_gating_batch_id".equals(key) && !cutoffSwitched) {
                variable = SNAPSHOT;
            }
            addLeafChanges(variable, key, before, after, changes);
            if (!UNCOUNTED_KEYS.contains(key)) {
                variables.add(variable);
            }
        }
        // A different strategy or gating setup always comes with another snapshot, so it is not a second variable.
        if (variables.contains(GENERATION_STRATEGY) || variables.contains(GATING)) {
            variables.remove(SNAPSHOT);
        }
        return new SettingComparison(
                singleVariable(variables.size(), !recordedOnce.isEmpty()),
                List.copyOf(variables),
                new Page<>(List.copyOf(changes), changes.size(), false),
                List.copyOf(recordedOnce)
        );
    }

    private static Boolean singleVariable(int variableCount, boolean incomplete) {
        if (variableCount > 1) {
            return false;
        }
        if (incomplete) {
            return null;
        }
        return variableCount == 1;
    }

    /** {@code retriever_config} repeats the top-level retriever settings; only what is missing there is kept. */
    private static Map<String, JsonNode> settings(JsonNode config) {
        Map<String, JsonNode> values = new TreeMap<>();
        if (config == null) {
            return values;
        }
        config.path("retriever_config").properties().forEach(entry -> {
            if (!"candidate_pool_k".equals(entry.getKey())) {
                values.put(entry.getKey(), entry.getValue());
            }
        });
        config.properties().forEach(entry -> {
            if (!"retriever_config".equals(entry.getKey()) && !entry.getKey().startsWith("official_")) {
                values.put(entry.getKey(), entry.getValue());
            }
        });
        values.keySet().removeAll(IDENTITY_KEYS);
        return values;
    }

    private static String variable(String key) {
        String variable = VARIABLES.get(key);
        if (variable != null) {
            return variable;
        }
        if (key.startsWith("rule_m") || key.startsWith("diversity_threshold_")) {
            return GATING;
        }
        if (key.startsWith("multi_source_anchor_")) {
            return "multi_source_anchor";
        }
        if (key.equals("llm_provider") || key.equals("llm_fallback_models") || (key.startsWith("llm_") && key.endsWith("model"))) {
            return "llm_model";
        }
        return key;
    }

    /** Objects are reported per changed leaf so that one changed threshold is not buried in a whole policy. */
    private static void addLeafChanges(
            String variable,
            String path,
            JsonNode before,
            JsonNode after,
            List<SettingChange> changes
    ) {
        if (same(before, after)) {
            return;
        }
        if (before != null && after != null && before.isObject() && after.isObject()) {
            Set<String> names = new TreeSet<>();
            before.fieldNames().forEachRemaining(names::add);
            after.fieldNames().forEachRemaining(names::add);
            names.forEach(name -> addLeafChanges(variable, path + "." + name, before.get(name), after.get(name), changes));
            return;
        }
        changes.add(new SettingChange(variable, path, orNull(before), orNull(after)));
    }

    private static JsonNode orNull(JsonNode node) {
        return node == null ? JsonNodeFactory.instance.nullNode() : node;
    }

    private static boolean same(JsonNode left, JsonNode right) {
        if (left == null || right == null) {
            return left == right;
        }
        if (left.isNumber() && right.isNumber()) {
            return Double.compare(left.doubleValue(), right.doubleValue()) == 0;
        }
        return left.equals(right);
    }
}
