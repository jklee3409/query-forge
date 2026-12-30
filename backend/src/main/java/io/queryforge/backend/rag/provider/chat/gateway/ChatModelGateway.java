package io.queryforge.backend.rag.provider.chat.gateway;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionRequest;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult.Failure;
import io.queryforge.backend.rag.provider.chat.dto.ChatTransport;
import io.queryforge.backend.rag.provider.environment.model.ChatModelSettings.Stage;
import io.queryforge.backend.rag.provider.environment.service.RuntimeEnvService;
import io.queryforge.backend.rag.provider.usage.service.LlmUsageService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

@Slf4j
@Component
@RequiredArgsConstructor
public class ChatModelGateway {

    private static final String COMMON_CLIENT_KEY = "QUERY_FORGE_LLM_CLIENT";
    private static final String SCHEMA_MODELS_KEY = "QUERY_FORGE_LLM_STRUCTURED_OUTPUT_MODELS";
    private static final String GEMINI_TOP_P_KEY = "QUERY_FORGE_LLM_GEMINI_VERIFIED_TOP_P";
    // Read from GET /v1beta/models/gemini-2.5-flash-lite on 2026-12-27.
    private static final String DEFAULT_GEMINI_TOP_P = "gemini-2.5-flash-lite=0.95";
    private final RuntimeEnvService runtimeEnvService;
    private final HttpChatClient httpChatClient;
    private final SpringAiChatClient springAiChatClient;
    private final LlmUsageService llmUsageService;
    private final MeterRegistry meterRegistry;

    /** Throws {@code LlmCallBlockedException} instead of calling the model when the daily cost limit does not allow it. */
    public ChatCompletionResult complete(ChatCompletionRequest original) {
        ChatCompletionRequest request = original.responseSchema() == null || acceptsSchema(original.model())
                ? original : original.withoutResponseSchema();
        Supplier<ChatCompletionResult> call = route(request);
        ChatCompletionResult result;
        long startedAt = System.nanoTime();
        if (request.apiKey() == null || request.apiKey().isBlank()) {
            // The client reports the missing key without calling the provider.
            result = call.get();
        } else {
            LlmUsageService.Reservation reservation = llmUsageService.reserve(request);
            result = call.get();
            llmUsageService.settle(reservation, result);
        }
        measure(request, result, startedAt);
        if (!result.succeeded()) {
            logFailure(request, result);
        }
        return result;
    }

    /** For watching speed and failures. The llm_usage table stays the record of tokens and cost. */
    private void measure(ChatCompletionRequest request, ChatCompletionResult result, long startedAt) {
        // The configured provider and model can be any text, so only values from a fixed set become tags.
        Tags tags = Tags.of("stage", request.stage().name(), "provider", request.openAi() ? "openai" : "gemini");
        Timer.builder("queryforge.llm.call")
                .description("Time and outcome of one model call")
                .tags(tags)
                .tag("outcome", result.succeeded() ? "SUCCESS" : result.failure().type().name())
                .register(meterRegistry)
                .record(System.nanoTime() - startedAt, TimeUnit.NANOSECONDS);
        if (result.usage() != null) {
            meterRegistry.counter("queryforge.llm.tokens", tags.and("direction", "input")).increment(result.usage().inputTokens());
            meterRegistry.counter("queryforge.llm.tokens", tags.and("direction", "output")).increment(result.usage().outputTokens());
        }
    }

    /** Providers reject a schema for models that do not support it. The other models get the plain JSON mode. */
    private boolean acceptsSchema(String model) {
        return Arrays.stream(runtimeEnvService.getOrDefault(SCHEMA_MODELS_KEY, "").split(","))
                .anyMatch(listed -> listed.trim().equals(model));
    }

    private void logFailure(ChatCompletionRequest request, ChatCompletionResult result) {
        Failure failure = result.failure();
        // Exception messages can hold the request URL or the response text, so only the type is logged.
        log.warn("Chat model call failed. stage={}, provider={}, model={}, transport={}, httpCalls={}, type={}, "
                        + "status={}, cause={}, rootCause={}, providerError={}",
                request.stage(), request.provider(), request.model(), result.transport(), result.httpCalls(),
                failure.type(), failure.statusCode(),
                typeName(failure.cause()), typeName(NestedExceptionUtils.getRootCause(failure.cause())),
                failure.providerError());
    }

    private String typeName(Throwable exception) {
        return exception == null ? null : exception.getClass().getSimpleName();
    }

    private Supplier<ChatCompletionResult> route(ChatCompletionRequest request) {
        if (transport(request.stage()) == ChatTransport.HTTP) {
            return () -> httpChatClient.complete(request);
        }
        if (request.openAi()) {
            return () -> springAiChatClient.complete(request, null);
        }
        // Spring AI always sends topP to Gemini, so a model without a verified default stays on direct HTTP.
        Double topP = verifiedGeminiTopP().get(request.model());
        return topP == null
                ? () -> httpChatClient.complete(request) : () -> springAiChatClient.complete(request, topP);
    }

    public void requireSupportedClient(Stage stage) {
        transport(stage);
    }

    private ChatTransport transport(Stage stage) {
        String stageKey = "QUERY_FORGE_LLM_" + stage.name() + "_CLIENT";
        String stageClient = client(stageKey);
        if (!stageClient.isEmpty()) {
            return switch (stageClient) {
                case "http" -> ChatTransport.HTTP;
                case "spring_ai" -> ChatTransport.SPRING_AI;
                default -> throw new IllegalStateException(
                        stageKey + "=" + stageClient + " is not a supported chat client; use http or spring_ai");
            };
        }
        String commonClient = client(COMMON_CLIENT_KEY);
        if (commonClient.isEmpty()) {
            return ChatTransport.SPRING_AI;
        }
        // The common key has always treated values other than Spring AI as direct HTTP.
        return "spring_ai".equals(commonClient) || "spring-ai".equals(commonClient)
                ? ChatTransport.SPRING_AI : ChatTransport.HTTP;
    }

    private String client(String key) {
        return runtimeEnvService.getOrDefault(key, "").trim().toLowerCase(Locale.ROOT);
    }

    private Map<String, Double> verifiedGeminiTopP() {
        String configured = runtimeEnvService.getOrDefault(GEMINI_TOP_P_KEY, DEFAULT_GEMINI_TOP_P).trim();
        Map<String, Double> values = new HashMap<>();
        if (configured.isEmpty()) {
            return values;
        }
        for (String entry : configured.split(",", -1)) {
            int delimiter = entry.indexOf('=');
            String model = delimiter < 0 ? "" : entry.substring(0, delimiter).trim();
            double topP = topP(entry.substring(delimiter + 1));
            if (model.isEmpty() || !(topP >= 0 && topP <= 1) || values.putIfAbsent(model, topP) != null) {
                throw new IllegalStateException(
                        GEMINI_TOP_P_KEY + " has an invalid entry '" + entry.trim() + "'; use model=value,model=value");
            }
        }
        return values;
    }

    private double topP(String value) {
        try {
            return Double.parseDouble(value.trim());
        } catch (NumberFormatException ignored) {
            return Double.NaN;
        }
    }
}
