package io.queryforge.backend.rag.retrieval.agentic.planning.prompt;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.queryforge.backend.rag.retrieval.memory.model.MemoryCandidate;
import io.queryforge.backend.rag.runtime.configuration.dto.ChatConfigDtos;
import lombok.RequiredArgsConstructor;

import java.util.List;

@RequiredArgsConstructor
public final class PlannerPrompt {

    public static final String SYSTEM_PROMPT = """
            You are the query-planning stage of a domain-scoped technical-document RAG system.
            Split the user's query into retrieval subqueries only inside the currently selected technical domain.
            Do not route to other domains, do not mention cross-domain execution, and do not invent unsupported technologies.
            Prefer concise retrieval-oriented English/code-mixed technical terms when the source domain language is English.
            Return strict JSON with this shape:
            {
              "subqueries": [
                {"query": "retrieval query", "intent": "short intent label", "weight": 1.0}
              ]
            }
            """;
    private static final int MEMORY_HINT_LIMIT = 5;
    private final ObjectMapper objectMapper;

    public String userPrompt(
            String rawQuery,
            ChatConfigDtos.ChatRuntimeConfigResponse config,
            JsonNode domainContext,
            List<MemoryCandidate> memoryHints,
            int maxSubqueries
    ) {
        try {
            ObjectNode payload = objectMapper.createObjectNode();
            payload.put("raw_query", safeTrim(rawQuery));
            payload.put("query_language", looksKorean(rawQuery) ? "ko" : "en");
            payload.put("max_subqueries", maxSubqueries);
            payload.put("technical_domain", safeTrim(config.displayName()));
            payload.put("domain_key", safeTrim(config.domainKey()));
            payload.put("source_language", safeTrim(config.sourceLanguage()));
            payload.set("domain_context", domainContext == null ? objectMapper.createObjectNode() : domainContext);
            payload.set("memory_hints", memoryHints(memoryHints));
            payload.put(
                    "domain_guardrail",
                    "Every subquery must stay inside the current domain: " + safeTrim(config.displayName())
            );
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(payload);
        } catch (Exception ignored) {
            return "{}";
        }
    }

    private ArrayNode memoryHints(List<MemoryCandidate> memoryHints) {
        ArrayNode rows = objectMapper.createArrayNode();
        if (memoryHints == null || memoryHints.isEmpty()) {
            return rows;
        }
        for (int index = 0; index < Math.min(MEMORY_HINT_LIMIT, memoryHints.size()); index++) {
            MemoryCandidate memory = memoryHints.get(index);
            ObjectNode row = rows.addObject();
            row.put("query_text", safeTrim(memory.queryText()));
            row.put("target_doc_id", safeTrim(memory.targetDocId()));
            row.set("target_chunk_ids", memory.targetChunkIds() == null ? objectMapper.createArrayNode() : memory.targetChunkIds());
            row.put("generation_strategy", safeTrim(memory.generationStrategy()));
            row.put("similarity", memory.similarity());
        }
        return rows;
    }

    private String safeTrim(String value) {
        return value == null ? "" : value.trim();
    }

    private boolean looksKorean(String value) {
        return value != null && value.codePoints().anyMatch(codePoint -> codePoint >= 0xAC00 && codePoint <= 0xD7A3);
    }
}
