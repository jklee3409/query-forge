package io.queryforge.backend.rag.retrieval.rewrite.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.queryforge.backend.rag.provider.environment.model.ChatModelSettings;
import io.queryforge.backend.rag.provider.environment.model.ChatModelSettings.Stage;
import io.queryforge.backend.rag.provider.environment.model.RewriteModelSelection;
import io.queryforge.backend.rag.provider.environment.service.RuntimeEnvService;
import io.queryforge.backend.rag.provider.springai.gateway.SpringAiChatGateway;
import io.queryforge.backend.rag.retrieval.memory.model.MemoryCandidate;
import io.queryforge.backend.rag.retrieval.rewrite.dto.RewriteDtos;
import io.queryforge.backend.rag.retrieval.rewrite.dto.RewriteDtos.CandidateTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

@Component
public class RewriteCandidateService {

    private static final List<String> PROMPT_FILENAMES = List.of(
            "selective_rewrite_v3.md",
            "selective_rewrite_v2.md",
            "selective_rewrite_v1.md"
    );
    private static final int MEMORY_CANDIDATE_LIMIT = 5;
    private final ObjectMapper objectMapper;
    private final RuntimeEnvService runtimeEnvService;
    private final SpringAiChatGateway springAiChatGateway;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    @Autowired
    public RewriteCandidateService(
            ObjectMapper objectMapper,
            RuntimeEnvService runtimeEnvService,
            SpringAiChatGateway springAiChatGateway
    ) {
        this.objectMapper = objectMapper;
        this.runtimeEnvService = runtimeEnvService;
        this.springAiChatGateway = springAiChatGateway;
    }

    public RewriteCandidateService(ObjectMapper objectMapper, RuntimeEnvService runtimeEnvService) {
        this(objectMapper, runtimeEnvService, null);
    }

    private record PromptAsset(String id, String text) {
    }

    public List<CandidateTemplate> buildCandidates(
            String rawQuery,
            JsonNode sessionContext,
            List<MemoryCandidate> memories,
            int candidateCount,
            String rewriteQueryProfile,
            boolean anchorInjectionEnabled,
            JsonNode domainContext
    ) {
        return buildCandidates(rawQuery, sessionContext, memories, candidateCount, rewriteQueryProfile,
                anchorInjectionEnabled, domainContext, null);
    }

    public List<CandidateTemplate> buildCandidates(
            String rawQuery, JsonNode sessionContext, List<MemoryCandidate> memories, int candidateCount,
            String rewriteQueryProfile, boolean anchorInjectionEnabled, JsonNode domainContext,
            RewriteModelSelection modelSelection
    ) {
        return buildCandidates(rawQuery, sessionContext, memories, candidateCount, rewriteQueryProfile,
                anchorInjectionEnabled, domainContext, modelSelection, null);
    }

    public RewriteDtos.CandidateGeneration buildObservedCandidates(
            String rawQuery,
            JsonNode sessionContext,
            List<MemoryCandidate> memories,
            int candidateCount,
            String rewriteQueryProfile,
            boolean anchorInjectionEnabled,
            JsonNode domainContext
    ) {
        return buildObservedCandidates(rawQuery, sessionContext, memories, candidateCount, rewriteQueryProfile,
                anchorInjectionEnabled, domainContext, null);
    }

    public RewriteDtos.CandidateGeneration buildObservedCandidates(
            String rawQuery, JsonNode sessionContext, List<MemoryCandidate> memories, int candidateCount,
            String rewriteQueryProfile, boolean anchorInjectionEnabled, JsonNode domainContext,
            RewriteModelSelection modelSelection
    ) {
        long started = System.nanoTime();
        Observation observation = new Observation();
        List<CandidateTemplate> candidates = buildCandidates(rawQuery, sessionContext, memories, candidateCount,
                rewriteQueryProfile, anchorInjectionEnabled, domainContext, modelSelection, observation);
        return new RewriteDtos.CandidateGeneration(candidates, new RewriteDtos.GenerationDiagnostics(
                observation.attemptCount > 0, observation.succeeded, !observation.succeeded && !candidates.isEmpty(),
                observation.attemptCount, observation.promptAssetId, observation.provider, observation.model,
                observation.succeeded ? null : observation.failureReason, (System.nanoTime() - started) / 1_000_000L
        ), observation.promptMemories);
    }

    private List<CandidateTemplate> buildCandidates(
            String rawQuery,
            JsonNode sessionContext,
            List<MemoryCandidate> memories,
            int candidateCount,
            String rewriteQueryProfile,
            boolean anchorInjectionEnabled,
            JsonNode domainContext,
            RewriteModelSelection modelSelection,
            Observation observation
    ) {
        int limitedCount = Math.max(1, Math.min(candidateCount, 2));
        List<CandidateTemplate> fallback = heuristicCandidates(rawQuery, sessionContext, memories, limitedCount);
        Optional<PromptAsset> promptAsset = resolvePromptAsset(rewriteQueryProfile);
        if (promptAsset.isEmpty()) {
            if (observation != null) observation.failureReason = "prompt_unavailable";
            return fallback;
        }
        if (observation != null) observation.promptAssetId = promptAsset.get().id();
        Optional<List<CandidateTemplate>> llmCandidates = requestLlmCandidates(
                promptAsset.get(), rawQuery, sessionContext, memories, limitedCount,
                rewriteQueryProfile, anchorInjectionEnabled, domainContext, modelSelection, observation
        );
        if (observation != null) observation.succeeded = llmCandidates.isPresent();
        return llmCandidates.orElse(fallback);
    }

    private static final class Observation {
        private int attemptCount;
        private boolean succeeded;
        private String promptAssetId;
        private String provider;
        private String model;
        private String failureReason = "provider_unavailable";
        private JsonNode promptMemories;

        void attempted(String provider, String model) {
            attemptCount++;
            this.provider = provider;
            this.model = model;
            failureReason = "provider_response_unusable";
        }
    }

    private Optional<PromptAsset> resolvePromptAsset(String rewriteQueryProfile) {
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

    private Optional<List<CandidateTemplate>> requestLlmCandidates(
            PromptAsset promptAsset,
            String rawQuery,
            JsonNode sessionContext,
            List<MemoryCandidate> memories,
            int candidateCount,
            String rewriteQueryProfile,
            boolean anchorInjectionEnabled,
            JsonNode domainContext,
            RewriteModelSelection modelSelection,
            Observation observation
    ) {
        String provider = modelSelection == null ? ChatModelSettings.provider(runtimeEnvService) : modelSelection.provider();
        if (modelSelection == null) {
            Optional<List<CandidateTemplate>> springAiCandidates = requestSpringAiCandidates(
                    provider, promptAsset, rawQuery, sessionContext, memories, candidateCount, rewriteQueryProfile,
                    anchorInjectionEnabled, domainContext, observation
            );
            if (springAiCandidates.isPresent()) {
                return springAiCandidates;
            }
        }
        if (provider.startsWith("openai")) {
            return requestOpenAiCandidates(
                    promptAsset,
                    rawQuery,
                    sessionContext,
                    memories,
                    candidateCount,
                    rewriteQueryProfile,
                    anchorInjectionEnabled,
                    domainContext, modelSelection, observation
            );
        }
        return requestGeminiCandidates(
                promptAsset,
                rawQuery,
                sessionContext,
                memories,
                candidateCount,
                rewriteQueryProfile,
                anchorInjectionEnabled,
                domainContext, modelSelection, observation
        );
    }

    private Optional<List<CandidateTemplate>> requestSpringAiCandidates(
            String provider,
            PromptAsset promptAsset,
            String rawQuery,
            JsonNode sessionContext,
            List<MemoryCandidate> memories,
            int candidateCount,
            String rewriteQueryProfile,
            boolean anchorInjectionEnabled,
            JsonNode domainContext,
            Observation observation
    ) {
        if (springAiChatGateway == null) {
            return Optional.empty();
        }
        String userPrompt = buildRewriteUserPrompt(rawQuery, sessionContext, memories, candidateCount,
                rewriteQueryProfile, anchorInjectionEnabled, domainContext);
        if (observation == null) {
            return springAiChatGateway.completeJson(provider, promptAsset.text(), userPrompt)
                    .flatMap(content -> parseCandidatePayload(content, candidateCount));
        }
        SpringAiChatGateway.Completion completion = springAiChatGateway.completeJsonObserved(
                provider, promptAsset.text(), userPrompt
        );
        if (!completion.attempted()) {
            return Optional.empty();
        }
        observeAttempt(observation, "spring_ai", completion.model(), userPrompt);
        return parseCandidatePayload(completion.content(), candidateCount);
    }

    private Optional<List<CandidateTemplate>> requestGeminiCandidates(
            PromptAsset promptAsset,
            String rawQuery,
            JsonNode sessionContext,
            List<MemoryCandidate> memories,
            int candidateCount,
            String rewriteQueryProfile,
            boolean anchorInjectionEnabled,
            JsonNode domainContext,
            RewriteModelSelection modelSelection,
            Observation observation
    ) {
        String apiKey = modelSelection == null ? firstNonBlank(
                runtimeEnvService.get("QUERY_FORGE_GEMINI_API_KEY"),
                runtimeEnvService.get("GEMINI_API_KEY"),
                runtimeEnvService.get("GOOGLE_API_KEY")
        ) : modelSelection.apiKey(runtimeEnvService::get);
        if (apiKey.isBlank()) {
            return Optional.empty();
        }
        ChatModelSettings settings = ChatModelSettings.direct(runtimeEnvService, Stage.REWRITE, false);
        String model = modelSelection == null ? settings.model() : modelSelection.model();
        try {
            ObjectNode payload = objectMapper.createObjectNode();
            ObjectNode systemInstruction = payload.putObject("systemInstruction");
            ArrayNode systemParts = systemInstruction.putArray("parts");
            systemParts.addObject().put("text", promptAsset.text());

            ArrayNode contents = payload.putArray("contents");
            ObjectNode userNode = contents.addObject();
            userNode.put("role", "user");
            ArrayNode userParts = userNode.putArray("parts");
            String userPrompt = buildRewriteUserPrompt(rawQuery, sessionContext, memories, candidateCount,
                    rewriteQueryProfile, anchorInjectionEnabled, domainContext);
            userParts.addObject().put("text", userPrompt);

            ObjectNode generationConfig = payload.putObject("generationConfig");
            generationConfig.put("responseMimeType", "application/json");
            generationConfig.put("temperature", 0.2d);
            generationConfig.put("maxOutputTokens", settings.maxOutputTokens());

            String encodedModel = URLEncoder.encode(model, StandardCharsets.UTF_8);
            URI uri = URI.create(
                    settings.baseUrl().replaceAll("/+$", "")
                            + "/v1beta/models/"
                            + encodedModel
                            + ":generateContent?key="
                            + URLEncoder.encode(apiKey, StandardCharsets.UTF_8)
            );
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(uri)
                    .timeout(Duration.ofSeconds(45))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
                    .build();
            observeAttempt(observation, "gemini", model, userPrompt);
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 400) {
                return Optional.empty();
            }
            JsonNode root = objectMapper.readTree(response.body() == null ? "{}" : response.body());
            String content = extractGeminiText(root);
            return parseCandidatePayload(content, candidateCount);
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    private Optional<List<CandidateTemplate>> requestOpenAiCandidates(
            PromptAsset promptAsset,
            String rawQuery,
            JsonNode sessionContext,
            List<MemoryCandidate> memories,
            int candidateCount,
            String rewriteQueryProfile,
            boolean anchorInjectionEnabled,
            JsonNode domainContext,
            RewriteModelSelection modelSelection,
            Observation observation
    ) {
        String apiKey = modelSelection == null ? runtimeEnvService.getOrDefault("OPENAI_API_KEY", "").trim()
                : modelSelection.apiKey(runtimeEnvService::get);
        if (apiKey.isBlank()) {
            return Optional.empty();
        }
        ChatModelSettings settings = ChatModelSettings.direct(runtimeEnvService, Stage.REWRITE, true);
        String model = modelSelection == null ? settings.model() : modelSelection.model();
        try {
            ObjectNode payload = objectMapper.createObjectNode();
            payload.put("model", model);
            payload.put("temperature", 0.2d);
            payload.put("max_tokens", settings.maxOutputTokens());
            payload.putObject("response_format").put("type", "json_object");
            ArrayNode messages = payload.putArray("messages");
            messages.addObject()
                    .put("role", "system")
                    .put("content", promptAsset.text());
            String userPrompt = buildRewriteUserPrompt(rawQuery, sessionContext, memories, candidateCount,
                    rewriteQueryProfile, anchorInjectionEnabled, domainContext);
            messages.addObject().put("role", "user").put("content", userPrompt);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(settings.baseUrl().replaceAll("/+$", "") + "/chat/completions"))
                    .timeout(Duration.ofSeconds(45))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
                    .build();
            observeAttempt(observation, "openai", model, userPrompt);
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 400) {
                return Optional.empty();
            }
            JsonNode root = objectMapper.readTree(response.body() == null ? "{}" : response.body());
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                return Optional.empty();
            }
            String content = choices.get(0).path("message").path("content").asText("");
            return parseCandidatePayload(content, candidateCount);
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    private void observeAttempt(Observation observation, String provider, String model, String userPrompt) {
        if (observation != null) {
            observation.attempted(provider, model);
            observation.promptMemories = readJsonObject(userPrompt)
                    .map(node -> node.get("top_memory_candidates"))
                    .orElse(null);
        }
    }

    private String buildRewriteUserPrompt(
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

    private Optional<List<CandidateTemplate>> parseCandidatePayload(String rawContent, int candidateCount) {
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

    private String extractGeminiText(JsonNode root) {
        JsonNode candidates = root.path("candidates");
        if (!candidates.isArray() || candidates.isEmpty()) {
            return "";
        }
        JsonNode parts = candidates.get(0).path("content").path("parts");
        if (!parts.isArray() || parts.isEmpty()) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        for (JsonNode part : parts) {
            String text = part.path("text").asText("");
            if (!text.isBlank()) {
                if (builder.length() > 0) {
                    builder.append('\n');
                }
                builder.append(text);
            }
        }
        return builder.toString().trim();
    }

    private List<CandidateTemplate> heuristicCandidates(
            String rawQuery,
            JsonNode sessionContext,
            List<MemoryCandidate> memories,
            int candidateCount
    ) {
        String normalizedRaw = normalizeWhitespace(rawQuery);
        String memoryAnchor = memories.isEmpty() ? normalizedRaw : normalizeWhitespace(memories.getFirst().queryText());
        if (memoryAnchor.length() > 140) {
            memoryAnchor = memoryAnchor.substring(0, 140).trim();
        }
        String prevQuestion = sessionContext == null ? "" : safeTrim(sessionContext.path("previous_user_question").asText(""));
        String prevSummary = sessionContext == null ? "" : safeTrim(sessionContext.path("previous_assistant_summary").asText(""));
        String contextPrefix = normalizeWhitespace((prevQuestion + " " + prevSummary).trim());

        List<CandidateTemplate> base = List.of(
                new CandidateTemplate(
                        "explicit_standalone",
                        normalizeWhitespace((contextPrefix.isBlank() ? "" : contextPrefix + " ") + normalizedRaw)
                ),
                new CandidateTemplate(
                        "product_version_anchored",
                        normalizeWhitespace(normalizedRaw + " " + memoryAnchor)
                ),
                new CandidateTemplate(
                        "error_or_task_focused",
                        normalizeWhitespace(normalizedRaw + " 오류 원인 해결 절차")
                )
        );
        List<CandidateTemplate> deduped = new ArrayList<>();
        LinkedHashSet<String> keys = new LinkedHashSet<>();
        for (CandidateTemplate candidate : base) {
            String key = candidate.query().toLowerCase(Locale.ROOT);
            if (!keys.add(key)) {
                continue;
            }
            deduped.add(candidate);
            if (deduped.size() >= candidateCount) {
                break;
            }
        }
        if (deduped.isEmpty()) {
            deduped.add(new CandidateTemplate("explicit_standalone", normalizedRaw));
        }
        return deduped;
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
