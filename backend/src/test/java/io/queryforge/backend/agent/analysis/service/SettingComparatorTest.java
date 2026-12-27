package io.queryforge.backend.agent.analysis.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.SettingChange;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.SettingComparison;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SettingComparatorTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void ignoresNamesAndGeneratedIdentifiers() throws Exception {
        var result = compare(
                "{'experiment_key':'a','run_name':'first','rewrite_threshold':0.05}",
                "{'experiment_key':'b','run_name':'second','rewrite_threshold':0.05}");

        assertThat(result.changes().items()).isEmpty();
        assertThat(result.variables()).isEmpty();
        assertThat(result.singleVariable()).isFalse();
    }

    @Test
    void reportsOneChangedSettingAsASingleVariable() throws Exception {
        var result = compare(
                "{'stage_cutoff_enabled':true,'stage_cutoff_level':'rule_plus_llm','llm_rpm':1000}",
                "{'stage_cutoff_enabled':true,'stage_cutoff_level':'rule_only','llm_rpm':500}");

        assertThat(result.singleVariable()).isTrue();
        assertThat(result.variables()).containsExactly("stage_cutoff");
        assertThat(result.changes().items()).extracting(SettingChange::key).containsExactly("llm_rpm", "stage_cutoff_level");
    }

    @Test
    void treatsSettingsRecordedOnlyWhileTheCutoffIsOnAsPartOfIt() throws Exception {
        var result = compare(
                "{'stage_cutoff_enabled':true,'stage_cutoff_level':'rule_only','stage_cutoff_source_gating_batch_id':'s1'}",
                "{'stage_cutoff_enabled':false}");

        assertThat(result.singleVariable()).isTrue();
        assertThat(result.variables()).containsExactly("stage_cutoff");
        assertThat(result.recordedInOneRunOnly()).isEmpty();
    }

    @Test
    void doesNotCountTheSnapshotThatFollowsFromAnotherStrategy() throws Exception {
        String strategyA = "{'generation_strategy':'A','memory_generation_strategies':['A'],'snapshot_id':'s1'}";

        assertThat(compare(strategyA,
                "{'generation_strategy':'C','memory_generation_strategies':['C'],'snapshot_id':'s2'}").variables())
                .containsExactly("generation_strategy");
        assertThat(compare(strategyA,
                "{'generation_strategy':'A','memory_generation_strategies':['A'],'snapshot_id':'s2'}").variables())
                .containsExactly("snapshot");
    }

    @Test
    void rejectsSingleVariableWhenTwoSettingsDiffer() throws Exception {
        var result = compare(
                "{'rewrite_threshold':0.05,'rewrite_query_profile':'compact_anchor'}",
                "{'rewrite_threshold':0.1,'rewrite_query_profile':'detailed_intent'}");

        assertThat(result.singleVariable()).isFalse();
        assertThat(result.variables()).containsExactlyInAnyOrder("rewrite_threshold", "rewrite_query_profile");
    }

    @Test
    void cannotConfirmSingleVariableWhenASettingWasRecordedOnce() throws Exception {
        var result = compare(
                "{'rewrite_threshold':0.05,'rewrite_failure_policy':'fail_run'}",
                "{'rewrite_threshold':0.1}");

        assertThat(result.singleVariable()).isNull();
        assertThat(result.recordedInOneRunOnly()).containsExactly("rewrite_failure_policy");
        assertThat(result.variables()).containsExactly("rewrite_threshold");
    }

    @Test
    void reportsNestedChangesByLeafAndRetrieverSettingsOnce() throws Exception {
        var result = compare("""
                {'retriever_mode':'hybrid','retriever_config':{'retriever_mode':'hybrid','candidate_pool_k':50},
                 'rewrite_adoption_policy':{'thresholds':{'min_improvement':0.05,'max_length_ratio':4}}}
                """, """
                {'retriever_mode':'dense_only','retriever_config':{'retriever_mode':'dense_only','candidate_pool_k':50},
                 'rewrite_adoption_policy':{'thresholds':{'min_improvement':0.1,'max_length_ratio':4.0}}}
                """);

        assertThat(result.changes().items()).extracting(SettingChange::key)
                .containsExactly("retriever_mode", "rewrite_adoption_policy.thresholds.min_improvement");
    }

    private SettingComparison compare(String base, String target) throws Exception {
        return SettingComparator.compare(json(base), json(target));
    }

    private com.fasterxml.jackson.databind.JsonNode json(String value) throws Exception {
        return mapper.readTree(value.replace('\'', '"'));
    }
}
