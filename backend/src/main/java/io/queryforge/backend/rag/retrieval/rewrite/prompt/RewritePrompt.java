package io.queryforge.backend.rag.retrieval.rewrite.prompt;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.queryforge.backend.rag.provider.environment.service.RuntimeEnvService;
import io.queryforge.backend.rag.retrieval.memory.model.MemoryCandidate;
import lombok.RequiredArgsConstructor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

@RequiredArgsConstructor
public final class RewritePrompt {

    private static final List<String> PROMPT_FILENAMES = List.of(
            "selective_rewrite_v3.md",
            "selective_rewrite_v2.md",
            "selective_rewrite_v1.md"
    );
    private static final int MEMORY_CANDIDATE_LIMIT = 5;
    private final ObjectMapper objectMapper;
    private final RuntimeEnvService runtimeEnvService;

    public record PromptAsset(String id, String text) {
    }

    public Optional<PromptAsset> resolveAsset(String rewriteQueryProfile) {
        List<Path> roots = new ArrayList<>();
        String promptRootEnv = runtimeEnvService.getOrDefault("PROMPT_ROOT", "").trim();
        if (!promptRootEnv.isBlank()) {
            roots.add(Path.of(promptRootEnv));
        }
        roots.add(Path.of("../configs/prompts"));
        roots.add(Path.of("configs/prompts"));
        roots.add(Path.of("../../configs/prompts"));

        for (Path root : roots) {
            for (String filename : promptFilenames(rewriteQueryProfile)) {
                Path path = root.resolve("rewrite").resolve(filename).toAbsolutePath().normalize();
                if (!Files.exists(path)) {
                    continue;
                }
                try {
                    String text = Files.readString(path, StandardCharsets.UTF_8);
                    return Optional.of(new PromptAsset(filename, text));
                } catch (Exception ignored) {
                    // fall through to next candidate path
                }
            }
        }
        return Optional.empty();
    }

    private List<String> promptFilenames(String rewriteQueryProfile) {
        String normalized = rewriteQueryProfile == null ? "" : rewriteQueryProfile.trim().toLowerCase(Locale.ROOT);
        if ("detailed_intent".equals(normalized)) {
            List<String> filenames = new ArrayList<>();
            filenames.add("selective_rewrite_detailed_intent_v1.md");
            filenames.addAll(PROMPT_FILENAMES);
            return filenames;
        }
        return PROMPT_FILENAMES;
    }

    public String userPrompt(
            String rawQuery,
            JsonNode sessionContext,
            List<MemoryCandidate> memories,
            int candidateCount,
            String rewriteQueryProfile,
            boolean anchorInjectionEnabled,
            JsonNode domainContext
    ) {
        try {
            ObjectNode payload = objectMapper.createObjectNode();
            payload.put("raw_query", safeTrim(rawQuery));
            payload.put("query_language", looksKorean(rawQuery) ? "ko" : "en");
            payload.set("session_context", safeSessionContext(sessionContext));
            payload.set("domain_context", safeSessionContext(domainContext));
            payload.set("top_memory_candidates", topMemoryCandidates(memories, anchorInjectionEnabled));
            ObjectNode policy = payload.putObject("candidate_policy");
            policy.put("mode", "memory_expanded");
            policy.put("output_label", "expanded");
            policy.put("memory_allowed", true);
            policy.put("anchor_hints_allowed", anchorInjectionEnabled);
            payload.put("rewrite_query_profile", safeTrim(rewriteQueryProfile));
            payload.put("candidate_count", candidateCount);
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(payload);
        } catch (Exception ignored) {
            return "{}";
        }
    }

    public JsonNode includedMemories(String userPrompt) {
        try {
            return objectMapper.readTree(userPrompt).get("top_memory_candidates");
        } catch (Exception ignored) {
            return null;
        }
    }

    private JsonNode safeSessionContext(JsonNode value) {
        if (value == null || value.isNull()) {
            return objectMapper.createObjectNode();
        }
        return value;
    }

    private ArrayNode topMemoryCandidates(List<MemoryCandidate> memories, boolean anchorInjectionEnabled) {
        ArrayNode rows = objectMapper.createArrayNode();
        for (int index = 0; index < Math.min(MEMORY_CANDIDATE_LIMIT, memories.size()); index++) {
            MemoryCandidate memory = memories.get(index);
            ObjectNode row = rows.addObject();
            if (memory.memoryId() != null) {
                row.put("memory_id", memory.memoryId().toString());
            } else {
                row.put("memory_id", "");
            }
            row.put("query_text", safeTrim(memory.queryText()));
            row.put("synthetic_query", safeTrim(memory.queryText()));
            row.put("target_doc_id", safeTrim(memory.targetDocId()));
            row.set("target_chunk_ids", memory.targetChunkIds() == null ? objectMapper.createArrayNode() : memory.targetChunkIds());
            row.put("generation_strategy", safeTrim(memory.generationStrategy()));
            row.put("similarity", memory.similarity());
            row.put("source_gate_run_id", safeTrim(memory.sourceGateRunId()));
            row.put("source_gating_batch_id", safeTrim(memory.sourceGatingBatchId()));
            if (anchorInjectionEnabled) {
                row.set("glossary_terms", memory.glossaryTerms() == null ? objectMapper.createArrayNode() : memory.glossaryTerms());
                row.set("canonical_anchors", canonicalAnchors(memory.metadata()));
            }
        }
        return rows;
    }

    private JsonNode canonicalAnchors(JsonNode metadata) {
        if (metadata == null || !metadata.isObject()) {
            return objectMapper.createArrayNode();
        }
        JsonNode canonicalAnchors = metadata.path("canonical_anchors");
        return canonicalAnchors.isArray() ? canonicalAnchors : objectMapper.createArrayNode();
    }

    private String safeTrim(String value) {
        return value == null ? "" : value.trim();
    }

    private boolean looksKorean(String value) {
        return value != null && value.matches(".*\\p{IsHangul}.*");
    }
}
