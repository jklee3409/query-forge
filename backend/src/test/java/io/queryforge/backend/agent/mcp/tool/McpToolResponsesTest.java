package io.queryforge.backend.agent.mcp.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.Page;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class McpToolResponsesTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final McpToolResponses responses = new McpToolResponses(mapper);

    @Test
    void dropsItemsUntilTheResponseFitsAndSaysSo() throws Exception {
        Page<String> page = new Page<>(Collections.nCopies(20, "가".repeat(1_000)), 45, false);

        String json = text(page);

        JsonNode body = mapper.readTree(json);
        assertThat(json.length()).isLessThanOrEqualTo(McpToolResponses.MAX_JSON_CHARS);
        assertThat(body.path("items")).hasSize(11);
        assertThat(body.path("totalCount").asInt()).isEqualTo(45);
        assertThat(body.path("truncated").asBoolean()).isTrue();
    }

    @Test
    void keepsAPageThatFits() throws Exception {
        assertThat(mapper.readTree(text(new Page<>(List.of("a"), 1, false))).path("truncated").asBoolean()).isFalse();
    }

    @Test
    void roundsScoresToSixDecimals() throws Exception {
        var result = responses.single(() -> Map.of("delta", -0.012499999999999983));

        assertThat(((TextContent) result.content().getFirst()).text()).isEqualTo("{\"delta\":-0.0125}");
    }

    private String text(Page<String> page) {
        var result = responses.paged(() -> page, value -> value, (value, next) -> next);
        return ((TextContent) result.content().getFirst()).text();
    }
}
