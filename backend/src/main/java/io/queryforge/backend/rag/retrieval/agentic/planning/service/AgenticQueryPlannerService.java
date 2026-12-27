package io.queryforge.backend.rag.retrieval.agentic.planning.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionRequest;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult;
import io.queryforge.backend.rag.provider.chat.gateway.ChatModelGateway;
import io.queryforge.backend.rag.provider.environment.model.ChatModelSettings;
import io.queryforge.backend.rag.provider.environment.model.ChatModelSettings.Stage;
import io.queryforge.backend.rag.provider.environment.service.RuntimeEnvService;
import io.queryforge.backend.rag.retrieval.agentic.planning.dto.AgenticPlanningDtos;
import io.queryforge.backend.rag.retrieval.agentic.planning.prompt.PlannerPrompt;
import io.queryforge.backend.rag.retrieval.agentic.planning.prompt.PlannerResponseParser;
import io.queryforge.backend.rag.retrieval.memory.model.MemoryCandidate;
import io.queryforge.backend.rag.runtime.configuration.dto.ChatConfigDtos;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

@Component
public class AgenticQueryPlannerService {

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(45);
    private final ObjectMapper objectMapper;
    private final RuntimeEnvService runtimeEnvService;
    private final ChatModelGateway chatModelGateway;
    private final PlannerPrompt prompt;
    private final PlannerResponseParser responseParser;

    public AgenticQueryPlannerService(
            ObjectMapper objectMapper,
            RuntimeEnvService runtimeEnvService,
            ChatModelGateway chatModelGateway
    ) {
        this.objectMapper = objectMapper;
        this.runtimeEnvService = runtimeEnvService;
        this.chatModelGateway = chatModelGateway;
        this.prompt = new PlannerPrompt(objectMapper);
        this.responseParser = new PlannerResponseParser(objectMapper);
    }

    public AgenticPlanningDtos.AgenticQueryPlan plan(
            String rawQuery,
            ChatConfigDtos.ChatRuntimeConfigResponse config,
            JsonNode domainContext,
            List<MemoryCandidate> memoryHints,
            int maxSubqueries
    ) {
        int limitedMax = Math.max(1, Math.min(maxSubqueries, 4));
        ObjectNode fallbackMetadata = objectMapper.createObjectNode();
        fallbackMetadata.put("source", "fallback-original-query");
        Optional<PlannerPayload> payload = requestPlan(
                rawQuery, config, domainContext, memoryHints, limitedMax, fallbackMetadata
        );
        if (payload.isEmpty()) {
            return fallbackPlan(rawQuery, config, limitedMax, "planner unavailable or returned no valid subquery",
                    fallbackMetadata);
        }
        List<AgenticPlanningDtos.AgenticSubquery> subqueries = responseParser.normalizeSubqueries(
                rawQuery,
                payload.get().subqueries(),
                limitedMax
        );
        if (subqueries.isEmpty()) {
            return fallbackPlan(rawQuery, config, limitedMax, "planner returned empty subqueries", fallbackMetadata);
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
            String reason,
            ObjectNode metadata
    ) {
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
            int maxSubqueries,
            ObjectNode fallbackMetadata
    ) {
        String provider = ChatModelSettings.provider(runtimeEnvService);
        boolean openAi = provider.startsWith("openai");
        ChatModelSettings settings = ChatModelSettings.direct(runtimeEnvService, Stage.PLANNER, openAi);
        ChatCompletionResult result = chatModelGateway.complete(new ChatCompletionRequest(
                Stage.PLANNER,
                provider,
                settings.model(),
                settings.baseUrl(),
                ChatModelSettings.apiKey(runtimeEnvService, openAi),
                PlannerPrompt.SYSTEM_PROMPT,
                prompt.userPrompt(rawQuery, config, domainContext, memoryHints, maxSubqueries),
                0.1d,
                settings.maxOutputTokens(),
                REQUEST_TIMEOUT
        ));
        if (!result.succeeded()) {
            fallbackMetadata.put("failure_type", result.failure().type().name());
            fallbackMetadata.put("failure_status_code", result.failure().statusCode());
            return Optional.empty();
        }
        return responseParser.parse(result.text())
                .map(subqueries -> new PlannerPayload(openAi ? "openai" : "gemini", settings.model(), subqueries));
    }

    private String safeTrim(String value) {
        return value == null ? "" : value.trim();
    }

    private record PlannerPayload(
            String provider,
            String model,
            List<JsonNode> subqueries
    ) {
    }
}
