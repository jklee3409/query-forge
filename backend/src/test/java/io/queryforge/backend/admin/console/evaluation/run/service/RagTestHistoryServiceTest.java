package io.queryforge.backend.admin.console.evaluation.run.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.queryforge.backend.admin.console.evaluation.anchor.repository.RagRewriteAnchorRepository;
import io.queryforge.backend.admin.console.evaluation.run.dto.RagTestDtos;
import io.queryforge.backend.admin.console.evaluation.run.repository.RagTestRunRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RagTestHistoryServiceTest {

    private static final UUID RUN_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());

    @ParameterizedTest
    @CsvSource(nullValues = "null", value = {
            "2, selective_rewrite, 10, 10, 0, 0, clean, 10",
            "2, selective_rewrite, 10, 9, 1, 0, degraded, 10",
            "2, selective_rewrite, 10, 0, 10, 0, degraded, 10",
            "2, selective_rewrite, 0, 0, 0, 10, degraded, 10",
            "2, raw_only, 0, 0, 0, 0, not_applicable, null",
            "null, raw_only, 0, 0, 0, null, not_applicable, null",
            "null, selective_rewrite, 10, 10, 0, null, unknown, null",
            "2, selective_rewrite, 10, 0, 10, null, unknown, null"
    })
    void showsWhetherEveryRewriteWasGenerated(
            Integer policyVersion, String mode, int attempted, int succeeded, int failed, Integer unavailable,
            String status, Integer target
    ) {
        var retrieval = mapper.createObjectNode();
        retrieval.put("eval_policy_version", policyVersion);
        retrieval.putArray("active_modes").add("raw_only").add(mode);
        retrieval.put("rewrite_llm_attempted_count", attempted);
        retrieval.put("rewrite_llm_success_count", succeeded);
        retrieval.put("rewrite_llm_failure_count", failed);
        retrieval.put("rewrite_llm_unavailable_count", unavailable);

        RagTestDtos.RewriteValidity validity = validity(mapper.createObjectNode().set("retrieval", retrieval));

        assertThat(validity).isEqualTo(target == null
                ? new RagTestDtos.RewriteValidity(status, null, null, null, null)
                : new RagTestDtos.RewriteValidity(status, target, succeeded, failed, unavailable));
    }

    @Test
    void doesNotGuessForRunsWithoutRetrievalMetrics() {
        assertThat(validity(null).status()).isEqualTo("unknown");
        assertThat(validity(mapper.createObjectNode()).status()).isEqualTo("unknown");
    }

    private RagTestDtos.RewriteValidity validity(JsonNode metrics) {
        RagTestRunRepository runs = mock(RagTestRunRepository.class);
        RagRewriteAnchorRepository anchors = mock(RagRewriteAnchorRepository.class);
        RagTestDtos.RagTestRunRow stored = new RagTestDtos.RagTestRunRow(
                RUN_ID, "run", "completed", null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, metrics, null
        );
        when(runs.findRagTestRuns(10, null)).thenReturn(List.of(stored));
        when(runs.findRagTestRun(RUN_ID)).thenReturn(Optional.of(stored));
        when(anchors.findRagAnchorSummaries(anyList())).thenReturn(Map.of());
        RagTestHistoryService service = new RagTestHistoryService(anchors, runs, mapper);

        RagTestDtos.RagTestRunRow listed = service.listRagTestRuns(10).getFirst();

        assertThat(service.getRagTestRunDetail(RUN_ID, 10).run()).isEqualTo(listed);
        assertThat(mapper.valueToTree(listed).path("rewriteValidity").path("status").asText())
                .isEqualTo(listed.rewriteValidity().status());
        return listed.rewriteValidity();
    }
}
