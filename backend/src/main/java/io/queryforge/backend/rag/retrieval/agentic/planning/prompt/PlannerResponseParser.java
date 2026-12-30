package io.queryforge.backend.rag.retrieval.agentic.planning.prompt;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.queryforge.backend.rag.retrieval.agentic.planning.dto.AgenticPlanningDtos;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.converter.BeanOutputConverter;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

@RequiredArgsConstructor
public final class PlannerResponseParser {

    // Models sometimes put the JSON in a code block or between sentences, so only the first JSON object is read.
    private static final BeanOutputConverter<PlannerResponse> CONVERTER = new BeanOutputConverter<>(
            PlannerResponse.class,
            JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build(),
            text -> text.substring(Math.max(0, text.indexOf('{')))
    );
    // The merge treats every subquery equally. Stored plans and API responses keep the field.
    private static final double EQUAL_WEIGHT = 1.0d;

    private final ObjectMapper objectMapper;

    public static String jsonSchema() {
        return CONVERTER.getJsonSchema();
    }

    /** Empty when the text does not have the requested shape. What the subqueries say is checked separately. */
    public Optional<PlannerResponse> parse(String text) {
        try {
            return Optional.ofNullable(CONVERTER.convert(text)).filter(response -> response.subqueries() != null);
        } catch (JacksonException exception) {
            return Optional.empty();
        }
    }

    /** Drops blank and repeated queries and keeps at most {@code maxSubqueries}. */
    public List<AgenticPlanningDtos.AgenticSubquery> usableSubqueries(
            String rawQuery, PlannerResponse response, int maxSubqueries
    ) {
        List<AgenticPlanningDtos.AgenticSubquery> rows = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (PlannerResponse.Subquery candidate : response.subqueries()) {
            String query = candidate == null ? "" : normalizeWhitespace(candidate.query());
            if (rows.size() == maxSubqueries || query.isBlank() || !seen.add(query.toLowerCase(Locale.ROOT))) {
                continue;
            }
            int index = rows.size() + 1;
            String intent = normalizeWhitespace(candidate.intent());
            ObjectNode metadata = objectMapper.createObjectNode();
            metadata.put("raw_query_overlap", query.equalsIgnoreCase(safeTrim(rawQuery)));
            rows.add(new AgenticPlanningDtos.AgenticSubquery(
                    index, query, intent.isBlank() ? "subquery_" + index : intent, EQUAL_WEIGHT, metadata
            ));
        }
        return rows;
    }

    private String normalizeWhitespace(String value) {
        return safeTrim(value).replaceAll("\\s+", " ");
    }

    private String safeTrim(String value) {
        return value == null ? "" : value.trim();
    }
}
