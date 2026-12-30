package io.queryforge.backend.rag.retrieval.agentic.planning.prompt;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.queryforge.backend.rag.retrieval.agentic.planning.dto.AgenticPlanningDtos;
import lombok.RequiredArgsConstructor;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

@RequiredArgsConstructor
public final class PlannerResponseParser {

    // The merge treats every subquery equally. Stored plans and API responses keep the field.
    private static final double EQUAL_WEIGHT = 1.0d;

    private final ObjectMapper objectMapper;

    public Optional<List<JsonNode>> parse(String rawContent) {
        if (rawContent == null || rawContent.isBlank()) {
            return Optional.empty();
        }
        Optional<JsonNode> root = readJsonObject(unwrapJsonCodeFence(rawContent));
        if (root.isEmpty()) {
            return Optional.empty();
        }
        JsonNode subqueries = root.get().path("subqueries");
        if (!subqueries.isArray() || subqueries.isEmpty()) {
            subqueries = root.get().path("queries");
        }
        if (!subqueries.isArray() || subqueries.isEmpty()) {
            return Optional.empty();
        }
        List<JsonNode> rows = new ArrayList<>();
        subqueries.forEach(rows::add);
        return Optional.of(rows);
    }

    public List<AgenticPlanningDtos.AgenticSubquery> normalizeSubqueries(
            String rawQuery,
            List<JsonNode> candidates,
            int maxSubqueries
    ) {
        List<AgenticPlanningDtos.AgenticSubquery> rows = new ArrayList<>();
        LinkedHashSet<String> dedupe = new LinkedHashSet<>();
        int ordinal = 0;
        for (JsonNode candidate : candidates) {
            String query = candidate.isTextual()
                    ? normalizeWhitespace(candidate.asText(""))
                    : normalizeWhitespace(candidate.path("query").asText(""));
            if (query.isBlank()) {
                continue;
            }
            String key = query.toLowerCase(Locale.ROOT);
            if (!dedupe.add(key)) {
                continue;
            }
            ordinal++;
            String intent = candidate.isObject()
                    ? normalizeWhitespace(candidate.path("intent").asText("subquery_" + ordinal))
                    : "subquery_" + ordinal;
            ObjectNode metadata = objectMapper.createObjectNode();
            metadata.put("raw_query_overlap", query.equalsIgnoreCase(safeTrim(rawQuery)));
            rows.add(new AgenticPlanningDtos.AgenticSubquery(
                    ordinal,
                    query,
                    intent.isBlank() ? "subquery_" + ordinal : intent,
                    EQUAL_WEIGHT,
                    metadata
            ));
            if (rows.size() >= maxSubqueries) {
                break;
            }
        }
        return rows;
    }

    private Optional<JsonNode> readJsonObject(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(objectMapper.readTree(raw));
        } catch (Exception ignored) {
            int first = raw.indexOf('{');
            int last = raw.lastIndexOf('}');
            if (first >= 0 && last > first) {
                String trimmed = raw.substring(first, last + 1);
                try {
                    return Optional.of(objectMapper.readTree(trimmed));
                } catch (Exception ignoredAgain) {
                    return Optional.empty();
                }
            }
            return Optional.empty();
        }
    }

    private String unwrapJsonCodeFence(String raw) {
        String trimmed = safeTrim(raw);
        if (trimmed.startsWith("```")) {
            int firstBreak = trimmed.indexOf('\n');
            int lastFence = trimmed.lastIndexOf("```");
            if (firstBreak >= 0 && lastFence > firstBreak) {
                return trimmed.substring(firstBreak + 1, lastFence).trim();
            }
        }
        return trimmed;
    }

    private String normalizeWhitespace(String value) {
        return safeTrim(value).replaceAll("\\s+", " ");
    }

    private String safeTrim(String value) {
        return value == null ? "" : value.trim();
    }
}
