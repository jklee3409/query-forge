package io.queryforge.backend.rag.retrieval.agentic.planning.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.MeterRegistry;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionRequest;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult;
import io.queryforge.backend.rag.provider.chat.gateway.ChatModelGateway;
import io.queryforge.backend.rag.provider.environment.model.ChatModelSettings;
import io.queryforge.backend.rag.provider.environment.model.ChatModelSettings.Stage;
import io.queryforge.backend.rag.provider.environment.service.RuntimeEnvService;
import io.queryforge.backend.rag.retrieval.agentic.planning.dto.AgenticPlanningDtos;
import io.queryforge.backend.rag.retrieval.agentic.planning.prompt.PlannerPrompt;
import io.queryforge.backend.rag.retrieval.agentic.planning.prompt.PlannerResponse;
import io.queryforge.backend.rag.retrieval.agentic.planning.prompt.PlannerResponseParser;
import io.queryforge.backend.rag.retrieval.memory.model.MemoryCandidate;
import io.queryforge.backend.rag.runtime.configuration.dto.ChatConfigDtos;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.DigestUtils;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

@Slf4j
@Component
public class AgenticQueryPlannerService {

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(45);
    /** Stored with each plan to tell which prompt made it. */
    private static final String PROMPT_HASH = DigestUtils.md5DigestAsHex(
            PlannerPrompt.SYSTEM_PROMPT.getBytes(StandardCharsets.UTF_8));
    private final ObjectMapper objectMapper;
    private final RuntimeEnvService runtimeEnvService;
    private final ChatModelGateway chatModelGateway;
    private final MeterRegistry meterRegistry;
    private final PlannerPrompt prompt;
    private final PlannerResponseParser responseParser;

    public AgenticQueryPlannerService(
            ObjectMapper objectMapper,
            RuntimeEnvService runtimeEnvService,
            ChatModelGateway chatModelGateway,
            MeterRegistry meterRegistry
    ) {
        this.objectMapper = objectMapper;
        this.runtimeEnvService = runtimeEnvService;
        this.chatModelGateway = chatModelGateway;
        this.meterRegistry = meterRegistry;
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
        fallbackMetadata.put("planner_prompt_hash", PROMPT_HASH);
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
                prompt.userPrompt(rawQuery, config, domainContext, memoryHints, limitedMax),
                0.1d,
                settings.maxOutputTokens(),
                REQUEST_TIMEOUT,
                PlannerResponseParser.jsonSchema()
        ));
        if (!result.succeeded()) {
            fallbackMetadata.put("failure_type", result.failure().type().name());
            fallbackMetadata.put("failure_status_code", result.failure().statusCode());
            return fallbackPlan(rawQuery, config, limitedMax, "planner unavailable or returned no valid subquery",
                    fallbackMetadata);
        }
        Optional<PlannerResponse> response = responseParser.parse(result.text());
        if (response.isEmpty()) {
            reportUnusableReply("INVALID_FORMAT", provider, settings.model(), result.text(), fallbackMetadata);
            return fallbackPlan(rawQuery, config, limitedMax, "planner unavailable or returned no valid subquery",
                    fallbackMetadata);
        }
        List<AgenticPlanningDtos.AgenticSubquery> subqueries =
                responseParser.usableSubqueries(rawQuery, response.get(), limitedMax);
        if (subqueries.isEmpty()) {
            reportUnusableReply("NO_USABLE_SUBQUERY", provider, settings.model(), result.text(), fallbackMetadata);
            return fallbackPlan(rawQuery, config, limitedMax, "planner returned empty subqueries", fallbackMetadata);
        }
        countPlan("PLANNED");
        ObjectNode metadata = objectMapper.createObjectNode();
        metadata.put("planner_provider", openAi ? "openai" : "gemini");
        metadata.put("planner_prompt_hash", PROMPT_HASH);
        metadata.put("source", "llm-planner");
        return new AgenticPlanningDtos.AgenticQueryPlan(
                safeTrim(rawQuery),
                config.domainId(),
                safeTrim(config.domainKey()),
                safeTrim(config.displayName()),
                limitedMax,
                subqueries,
                settings.model(),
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
        countPlan(metadata.path("failure_type").asText());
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

    /** The gateway only logs failed calls. The reply can repeat the user's question, so its text is not logged. */
    private void reportUnusableReply(
            String failureType, String provider, String model, String reply, ObjectNode fallbackMetadata
    ) {
        fallbackMetadata.put("failure_type", failureType);
        log.warn("Planner reply could not be used, searching with the original query. "
                + "type={}, provider={}, model={}, replyLength={}", failureType, provider, model, reply.length());
    }

    /** The result is PLANNED or the failure type that made the search use the original question. */
    private void countPlan(String result) {
        meterRegistry.counter("queryforge.planner.plan", "result", result).increment();
    }

    private String safeTrim(String value) {
        return value == null ? "" : value.trim();
    }
}
