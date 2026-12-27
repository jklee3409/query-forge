package io.queryforge.backend.rag.retrieval.agentic.planning.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionRequest;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult;
import io.queryforge.backend.rag.provider.chat.gateway.HttpChatClient;
import io.queryforge.backend.rag.provider.environment.model.ChatModelSettings;
import io.queryforge.backend.rag.provider.environment.model.ChatModelSettings.Stage;
import io.queryforge.backend.rag.provider.environment.service.RuntimeEnvService;
import io.queryforge.backend.rag.provider.springai.gateway.SpringAiChatGateway;
import io.queryforge.backend.rag.retrieval.agentic.planning.dto.AgenticPlanningDtos;
import io.queryforge.backend.rag.retrieval.memory.model.MemoryCandidate;
import io.queryforge.backend.rag.runtime.configuration.dto.ChatConfigDtos;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

@Component
public class AgenticQueryPlannerService {

    private static final String SYSTEM_PROMPT = """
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
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(45);
    private final ObjectMapper objectMapper;
    private final RuntimeEnvService runtimeEnvService;
    private final SpringAiChatGateway springAiChatGateway;
    private final HttpChatClient httpChatClient;

    @Autowired
    public AgenticQueryPlannerService(
            ObjectMapper objectMapper,
            RuntimeEnvService runtimeEnvService,
            SpringAiChatGateway springAiChatGateway
    ) {
        this.objectMapper = objectMapper;
        this.runtimeEnvService = runtimeEnvService;
        this.springAiChatGateway = springAiChatGateway;
        this.httpChatClient = new HttpChatClient(objectMapper);
    }

    public AgenticQueryPlannerService(ObjectMapper objectMapper, RuntimeEnvService runtimeEnvService) {
        this(objectMapper, runtimeEnvService, null);
    }

    public AgenticPlanningDtos.AgenticQueryPlan plan(
            String rawQuery,
            ChatConfigDtos.ChatRuntimeConfigResponse config,
            JsonNode domainContext,
            List<MemoryCandidate> memoryHints,
            int maxSubqueries
    ) {
        int limitedMax = Math.max(1, Math.min(maxSubqueries, 4));
        Optional<PlannerPayload> payload = requestPlan(rawQuery, config, domainContext, memoryHints, limitedMax);
        if (payload.isEmpty()) {
            return fallbackPlan(rawQuery, config, limitedMax, "planner unavailable or returned no valid subquery");
        }
        List<AgenticPlanningDtos.AgenticSubquery> subqueries = normalizeSubqueries(
                rawQuery,
                payload.get().subqueries(),
                limitedMax
        );
        if (subqueries.isEmpty()) {
            return fallbackPlan(rawQuery, config, limitedMax, "planner returned empty subqueries");
        }
        ObjectNode metadata = objectMapper.createObjectNode();
        metadata.put("planner_provider", payload.get().provider());
        metadata.put("source", "llm-planner");
        return new AgenticPlanningDtos.AgenticQueryPlan(
                safeTrim(rawQuery),
                config.domainId(),
                safeTrim(config.domainKey()),
                safeTrim(config.displayName()),
                limitedMax,
                subqueries,
                payload.get().model(),
                false,
                null,
                metadata
        );
    }

    private AgenticPlanningDtos.AgenticQueryPlan fallbackPlan(
            String rawQuery,
            ChatConfigDtos.ChatRuntimeConfigResponse config,
            int maxSubqueries,
            String reason
    ) {
        ObjectNode metadata = objectMapper.createObjectNode();
        metadata.put("source", "fallback-original-query");
        AgenticPlanningDtos.AgenticSubquery subquery = new AgenticPlanningDtos.AgenticSubquery(
                1,
                safeTrim(rawQuery),
                "original_query",
                1.0d,
                objectMapper.createObjectNode()
        );
        return new AgenticPlanningDtos.AgenticQueryPlan(
                safeTrim(rawQuery),
                config.domainId(),
                safeTrim(config.domainKey()),
                safeTrim(config.displayName()),
                maxSubqueries,
                List.of(subquery),
                "fallback-original-query",
                true,
                reason,
                metadata
        );
    }

    private Optional<PlannerPayload> requestPlan(
            String rawQuery,
            ChatConfigDtos.ChatRuntimeConfigResponse config,
            JsonNode domainContext,
            List<MemoryCandidate> memoryHints,
            int maxSubqueries
    ) {
        String provider = ChatModelSettings.provider(runtimeEnvService);
        Optional<PlannerPayload> springAiPlan = requestSpringAiPlan(
                provider,
                rawQuery,
                config,
                domainContext,
                memoryHints,
                maxSubqueries
        );
        if (springAiPlan.isPresent()) {
            return springAiPlan;
        }
        return requestDirectPlan(provider, rawQuery, config, domainContext, memoryHints, maxSubqueries);
    }

    private Optional<PlannerPayload> requestSpringAiPlan(
            String provider,
            String rawQuery,
            ChatConfigDtos.ChatRuntimeConfigResponse config,
            JsonNode domainContext,
            List<MemoryCandidate> memoryHints,
            int maxSubqueries
    ) {
        if (springAiChatGateway == null) {
            return Optional.empty();
        }
        String model = ChatModelSettings.springAiModelLabel(runtimeEnvService, Stage.PLANNER, provider);
        return springAiChatGateway.completeJson(
                        provider,
                        SYSTEM_PROMPT,
                        buildPlannerPrompt(rawQuery, config, domainContext, memoryHints, maxSubqueries)
                )
                .flatMap(this::parsePlannerPayload)
                .map(subqueries -> new PlannerPayload("spring-ai", model, subqueries));
    }

    private Optional<PlannerPayload> requestDirectPlan(
            String provider,
            String rawQuery,
            ChatConfigDtos.ChatRuntimeConfigResponse config,
            JsonNode domainContext,
            List<MemoryCandidate> memoryHints,
            int maxSubqueries
    ) {
        boolean openAi = provider.startsWith("openai");
        ChatModelSettings settings = ChatModelSettings.direct(runtimeEnvService, Stage.PLANNER, openAi);
        ChatCompletionResult result = httpChatClient.complete(new ChatCompletionRequest(
                Stage.PLANNER,
                provider,
                settings.model(),
                settings.baseUrl(),
                ChatModelSettings.apiKey(runtimeEnvService, openAi),
                SYSTEM_PROMPT,
                buildPlannerPrompt(rawQuery, config, domainContext, memoryHints, maxSubqueries),
                0.1d,
                settings.maxOutputTokens(),
                REQUEST_TIMEOUT
        ));
        if (!result.succeeded()) {
            return Optional.empty();
        }
        return parsePlannerPayload(result.text())
                .map(subqueries -> new PlannerPayload(openAi ? "openai" : "gemini", settings.model(), subqueries));
    }

    private String buildPlannerPrompt(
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

    private Optional<List<JsonNode>> parsePlannerPayload(String rawContent) {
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

    private List<AgenticPlanningDtos.AgenticSubquery> normalizeSubqueries(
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
            double weight = candidate.isObject() ? candidate.path("weight").asDouble(1.0d) : 1.0d;
            ObjectNode metadata = objectMapper.createObjectNode();
            metadata.put("raw_query_overlap", query.equalsIgnoreCase(safeTrim(rawQuery)));
            rows.add(new AgenticPlanningDtos.AgenticSubquery(
                    ordinal,
                    query,
                    intent.isBlank() ? "subquery_" + ordinal : intent,
                    Math.max(0.0d, Math.min(1.0d, weight)),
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

    private boolean looksKorean(String value) {
        return value != null && value.codePoints().anyMatch(codePoint -> codePoint >= 0xAC00 && codePoint <= 0xD7A3);
    }

    private record PlannerPayload(
            String provider,
            String model,
            List<JsonNode> subqueries
    ) {
    }
}
