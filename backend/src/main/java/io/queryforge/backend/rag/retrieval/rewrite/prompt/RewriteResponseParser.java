package io.queryforge.backend.rag.retrieval.rewrite.prompt;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.queryforge.backend.rag.retrieval.rewrite.dto.RewriteDtos.CandidateTemplate;
import lombok.RequiredArgsConstructor;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

@RequiredArgsConstructor
public final class RewriteResponseParser {

    private final ObjectMapper objectMapper;

    public Optional<List<CandidateTemplate>> parse(String rawContent, int candidateCount) {
        if (rawContent == null || rawContent.isBlank()) {
            return Optional.empty();
        }
        String normalizedContent = unwrapJsonCodeFence(rawContent);
        JsonNode root = readJsonObject(normalizedContent).orElse(null);
        if (root == null) {
            return Optional.empty();
        }
        JsonNode candidates = root.path("candidates");
        if (!candidates.isArray() || candidates.isEmpty()) {
            return Optional.empty();
        }
        List<CandidateTemplate> normalized = normalizeCandidates(candidates, candidateCount);
        return normalized.isEmpty() ? Optional.empty() : Optional.of(normalized);
    }

    private List<CandidateTemplate> normalizeCandidates(JsonNode candidates, int candidateCount) {
        List<CandidateTemplate> rows = new ArrayList<>();
        LinkedHashSet<String> dedupe = new LinkedHashSet<>();
        int ordinal = 0;
        for (JsonNode row : candidates) {
            if (!row.isObject()) {
                continue;
            }
            String query = normalizeWhitespace(row.path("query").asText(""));
            if (query.isBlank()) {
                continue;
            }
            String dedupeKey = query.toLowerCase(Locale.ROOT);
            if (!dedupe.add(dedupeKey)) {
                continue;
            }
            ordinal += 1;
            String label = canonicalLabel(row.path("label").asText(""), ordinal);
            rows.add(new CandidateTemplate(label, query));
            if (rows.size() >= candidateCount) {
                break;
            }
        }
        return rows;
    }

    private String canonicalLabel(String label, int ordinal) {
        String normalized = safeTrim(label).toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "explicit_standalone" -> "explicit_standalone";
            case "standalone" -> "standalone";
            case "expanded" -> "expanded";
            case "product_version_anchored", "memory_anchored" -> "product_version_anchored";
            case "error_or_task_focused", "task_or_error_focused" -> "error_or_task_focused";
            default -> "candidate_" + ordinal;
        };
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

    private String safeTrim(String value) {
        return value == null ? "" : value.trim();
    }

    private String normalizeWhitespace(String value) {
        if (value == null) {
            return "";
        }
        return value.replaceAll("\\s+", " ").trim();
    }
}
