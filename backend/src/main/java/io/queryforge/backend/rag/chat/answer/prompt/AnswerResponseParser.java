package io.queryforge.backend.rag.chat.answer.prompt;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.queryforge.backend.rag.chat.answer.dto.ChatAnswerDtos.GeneratedAnswer;
import io.queryforge.backend.rag.chat.answer.exception.AnswerGenerationException;
import io.queryforge.backend.rag.retrieval.candidate.model.RetrievalDoc;
import lombok.RequiredArgsConstructor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

@RequiredArgsConstructor
public final class AnswerResponseParser {

    private final ObjectMapper objectMapper;

    public GeneratedAnswer parse(String rawContent, String modelName, List<RetrievalDoc> retrievedDocs) {
        if (rawContent == null || rawContent.isBlank()) {
            throw new AnswerGenerationException("chat answer generation returned empty content");
        }
        JsonNode root = readJsonObject(unwrapJsonCodeFence(rawContent));
        String answer = normalizeWhitespace(firstNonBlank(
                root.path("answer").asText(""),
                root.path("final_answer").asText(""),
                root.path("answer_text").asText("")
        ));
        if (answer.isBlank()) {
            throw new AnswerGenerationException("chat answer generation returned empty answer");
        }
        Map<String, String> chunkToDoc = new LinkedHashMap<>();
        LinkedHashSet<String> allowedDocIds = new LinkedHashSet<>();
        LinkedHashSet<String> allowedChunkIds = new LinkedHashSet<>();
        List<String> fallbackDocIds = new ArrayList<>();
        List<String> fallbackChunkIds = new ArrayList<>();
        for (RetrievalDoc row : retrievedDocs) {
            String chunkId = safeTrim(row.chunkId());
            String documentId = safeTrim(row.documentId());
            if (!chunkId.isBlank()) {
                allowedChunkIds.add(chunkId);
                fallbackChunkIds.add(chunkId);
                chunkToDoc.put(chunkId, documentId);
            }
            if (!documentId.isBlank()) {
                allowedDocIds.add(documentId);
                fallbackDocIds.add(documentId);
            }
        }

        List<String> citedChunkIds = filterAllowedIds(root.path("used_chunk_ids"), allowedChunkIds, fallbackChunkIds);
        List<String> citedDocumentIds = filterAllowedIds(root.path("used_document_ids"), allowedDocIds, fallbackDocIds);
        if (citedDocumentIds.isEmpty() && !citedChunkIds.isEmpty()) {
            LinkedHashSet<String> derived = new LinkedHashSet<>();
            for (String chunkId : citedChunkIds) {
                String documentId = chunkToDoc.get(chunkId);
                if (documentId != null && !documentId.isBlank()) {
                    derived.add(documentId);
                }
            }
            citedDocumentIds = List.copyOf(derived);
        }
        return new GeneratedAnswer(answer, citedDocumentIds, citedChunkIds, modelName);
    }

    private List<String> filterAllowedIds(JsonNode value, LinkedHashSet<String> allowedIds, List<String> fallbackIds) {
        LinkedHashSet<String> rows = new LinkedHashSet<>();
        if (value.isArray()) {
            for (JsonNode item : value) {
                String normalized = safeTrim(item.asText(""));
                if (!normalized.isBlank() && allowedIds.contains(normalized)) {
                    rows.add(normalized);
                }
            }
        }
        if (!rows.isEmpty()) {
            return List.copyOf(rows);
        }
        for (String fallbackId : fallbackIds) {
            String normalized = safeTrim(fallbackId);
            if (!normalized.isBlank() && allowedIds.contains(normalized)) {
                rows.add(normalized);
            }
            if (rows.size() >= 2) {
                break;
            }
        }
        return List.copyOf(rows);
    }

    private JsonNode readJsonObject(String raw) {
        try {
            return objectMapper.readTree(raw);
        } catch (Exception ignored) {
            int first = raw.indexOf('{');
            int last = raw.lastIndexOf('}');
            if (first >= 0 && last > first) {
                String trimmed = raw.substring(first, last + 1);
                try {
                    return objectMapper.readTree(trimmed);
                } catch (Exception ignoredAgain) {
                    throw new AnswerGenerationException("chat answer generation returned invalid json");
                }
            }
            throw new AnswerGenerationException("chat answer generation returned invalid json");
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

    private String firstNonBlank(String... values) {
        if (values == null || values.length == 0) {
            return "";
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return "";
    }
}
