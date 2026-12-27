package io.queryforge.backend.rag.chat.answer.prompt;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.queryforge.backend.rag.retrieval.candidate.model.RetrievalDoc;
import lombok.RequiredArgsConstructor;

import java.util.List;

@RequiredArgsConstructor
public final class AnswerPrompt {

    public static final String SYSTEM_PROMPT = """
            You are the answer-generation stage of a domain-scoped technical-document RAG system.
            Use only the provided context chunks.
            Respond in the user's query language.
            If the context is insufficient, say that clearly and do not invent APIs, behavior, versions, or configuration.
            Return strict JSON with this shape:
            {
              "answer": "final user-facing answer",
              "used_document_ids": ["document id"],
              "used_chunk_ids": ["chunk id"]
            }
            The cited ids must come only from the provided context.
            """;
    private static final int MAX_CONTEXT_CHUNKS = 6;
    private static final int MAX_CHUNK_TEXT_LENGTH = 1400;
    private final ObjectMapper objectMapper;

    public String userPrompt(
            String rawQuery,
            String finalQuery,
            String domainDisplayName,
            List<RetrievalDoc> retrievedDocs
    ) {
        try {
            ObjectNode payload = objectMapper.createObjectNode();
            payload.put("raw_query", safeTrim(rawQuery));
            payload.put("final_query", safeTrim(finalQuery));
            payload.put("query_language", looksKorean(rawQuery) ? "ko" : "en");
            payload.put("technical_domain", safeTrim(domainDisplayName));
            payload.put("context_chunk_count", Math.min(MAX_CONTEXT_CHUNKS, retrievedDocs.size()));
            payload.set("context_chunks", contextChunks(retrievedDocs));
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(payload);
        } catch (Exception exception) {
            throw new IllegalStateException("failed to build chat answer prompt", exception);
        }
    }

    private ArrayNode contextChunks(List<RetrievalDoc> retrievedDocs) {
        ArrayNode rows = objectMapper.createArrayNode();
        for (int index = 0; index < Math.min(MAX_CONTEXT_CHUNKS, retrievedDocs.size()); index++) {
            RetrievalDoc row = retrievedDocs.get(index);
            ObjectNode item = rows.addObject();
            item.put("rank", index + 1);
            item.put("document_id", safeTrim(row.documentId()));
            item.put("chunk_id", safeTrim(row.chunkId()));
            item.put("score", row.score());
            item.put("chunk_text", compactChunkText(row.chunkText()));
        }
        return rows;
    }

    private String compactChunkText(String value) {
        String normalized = normalizeWhitespace(value);
        if (normalized.length() <= MAX_CHUNK_TEXT_LENGTH) {
            return normalized;
        }
        return normalized.substring(0, MAX_CHUNK_TEXT_LENGTH).trim() + "...";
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

    private boolean looksKorean(String value) {
        return value != null && value.matches(".*\\p{IsHangul}.*");
    }
}
