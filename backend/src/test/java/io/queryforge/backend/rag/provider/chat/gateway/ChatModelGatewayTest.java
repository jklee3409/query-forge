package io.queryforge.backend.rag.provider.chat.gateway;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionRequest;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult.Failure;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult.FailureType;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult.Usage;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult;
import io.queryforge.backend.rag.provider.chat.dto.ChatTransport;
import io.queryforge.backend.rag.provider.environment.model.ChatModelSettings.Stage;
import io.queryforge.backend.rag.provider.environment.service.RuntimeEnvService;
import io.queryforge.backend.rag.provider.usage.exception.LlmCallBlockedException;
import io.queryforge.backend.rag.provider.usage.exception.LlmCallBlockedException.Reason;
import io.queryforge.backend.rag.provider.usage.service.LlmUsageService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ChatModelGatewayTest {

    private static final String COMMON_KEY = "QUERY_FORGE_LLM_CLIENT";
    private static final String TOP_P_KEY = "QUERY_FORGE_LLM_GEMINI_VERIFIED_TOP_P";
    private final Map<String, String> values = new HashMap<>();
    private final HttpChatClient httpChatClient = mock(HttpChatClient.class);
    private final SpringAiChatClient springAiChatClient = mock(SpringAiChatClient.class);
    private final LlmUsageService llmUsageService = mock(LlmUsageService.class);
    private final MeterRegistry meterRegistry = new SimpleMeterRegistry();
    private final ChatModelGateway gateway =
            new ChatModelGateway(environment(), httpChatClient, springAiChatClient, llmUsageService, meterRegistry);

    @ParameterizedTest
    @EnumSource(Stage.class)
    void usesSpringAiWhenNoClientIsConfigured(Stage stage) {
        assertSentOnceOverSpringAi(request(stage, "openai"), null);
    }

    @Test
    void blankClientsUseTheDefault() {
        values.put(COMMON_KEY, " ");
        values.put(stageKey(Stage.ANSWER), " ");

        assertSentOnceOverSpringAi(request(Stage.ANSWER, "openai"), null);
    }

    @ParameterizedTest
    @EnumSource(Stage.class)
    void stageClientTakesPrecedenceOverCommonClient(Stage stage) {
        values.put(COMMON_KEY, "spring_ai");
        values.put(stageKey(stage), " HTTP ");

        assertSentOnceOverHttp(request(stage, "openai"));
    }

    @ParameterizedTest
    @EnumSource(Stage.class)
    void stageClientDoesNotAffectOtherStages(Stage stage) {
        values.put(COMMON_KEY, "http");
        for (Stage other : Stage.values()) {
            if (other != stage) {
                values.put(stageKey(other), "spring_ai");
            }
        }

        assertSentOnceOverHttp(request(stage, "openai"));
    }

    @ParameterizedTest
    @EnumSource(Stage.class)
    void stageClientSelectsSpringAi(Stage stage) {
        values.put(COMMON_KEY, "http");
        values.put(stageKey(stage), "spring_ai");

        assertSentOnceOverSpringAi(request(stage, "openai"), null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"spring_ai", "spring-ai", " SPRING_AI "})
    void commonClientSelectsSpringAi(String client) {
        values.put(COMMON_KEY, client);

        assertSentOnceOverSpringAi(request(Stage.ANSWER, "openai"), null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"spring-ai", "direct"})
    void stageClientRejectsUnknownValues(String client) {
        values.put(COMMON_KEY, "http");
        values.put("QUERY_FORGE_LLM_PLANNER_CLIENT", client);

        assertThatThrownBy(() -> gateway.complete(request(Stage.PLANNER, "openai")))
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessage("QUERY_FORGE_LLM_PLANNER_CLIENT=" + client
                        + " is not a supported chat client; use http or spring_ai");
        verifyNoInteractions(httpChatClient, springAiChatClient);
    }

    @ParameterizedTest
    @ValueSource(strings = {"direct", "http", "unknown"})
    void otherCommonClientValuesKeepUsingHttp(String client) {
        values.put(COMMON_KEY, client);

        assertSentOnceOverHttp(request(Stage.ANSWER, "openai"));
    }

    @Test
    void readsClientOnEveryCall() {
        values.put(COMMON_KEY, "http");
        assertSentOnceOverHttp(request(Stage.REWRITE, "openai"));

        values.put("QUERY_FORGE_LLM_REWRITE_CLIENT", "htp");

        assertThatThrownBy(() -> gateway.complete(request(Stage.REWRITE, "openai")))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void geminiUsesSpringAiWithVerifiedTopP() {
        values.put(COMMON_KEY, "spring_ai");
        values.put(TOP_P_KEY, "other-model=1, test-model = 0.95");

        assertSentOnceOverSpringAi(request(Stage.ANSWER, "gemini"), 0.95d);
    }

    @Test
    void defaultGeminiModelHasVerifiedTopP() {
        values.put(COMMON_KEY, "spring_ai");

        assertSentOnceOverSpringAi(request(Stage.ANSWER, "gemini", "gemini-2.5-flash-lite"), 0.95d);
    }

    @Test
    void otherGeminiModelsHaveNoDefaultTopP() {
        values.put(COMMON_KEY, "spring_ai");

        assertSentOnceOverHttp(request(Stage.ANSWER, "gemini"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "other-model=0.95"})
    void geminiStaysOnHttpWithoutVerifiedTopP(String configured) {
        values.put(COMMON_KEY, "spring_ai");
        values.put(TOP_P_KEY, configured);

        assertSentOnceOverHttp(request(Stage.ANSWER, "gemini"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"test-model", "=0.95", "test-model=", "test-model=high", "test-model=1.1",
            "test-model=-0.1", "test-model=NaN", "test-model=0.9,", "test-model=0.9,test-model=0.95"})
    void invalidVerifiedTopPIsAConfigurationError(String configured) {
        values.put(COMMON_KEY, "spring_ai");
        values.put(TOP_P_KEY, configured);

        assertThatThrownBy(() -> gateway.complete(request(Stage.ANSWER, "gemini")))
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith(TOP_P_KEY + " has an invalid entry '")
                .hasMessageEndingWith("'; use model=value,model=value");
        verifyNoInteractions(httpChatClient, springAiChatClient);
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {"-, false", "other-model, false", "'other-model, test-model', true"})
    void sendsTheSchemaOnlyToListedModels(String listed, boolean sent) {
        if (listed != null) {
            values.put("QUERY_FORGE_LLM_STRUCTURED_OUTPUT_MODELS", listed);
        }
        ChatCompletionRequest plain = request(Stage.PLANNER, "openai");
        ChatCompletionRequest withSchema = new ChatCompletionRequest(plain.stage(), plain.provider(), plain.model(),
                plain.baseUrl(), plain.apiKey(), plain.systemPrompt(), plain.userPrompt(), plain.temperature(),
                plain.maxOutputTokens(), plain.timeout(), "{\"type\": \"object\"}");

        when(springAiChatClient.complete(any(), isNull()))
                .thenReturn(new ChatCompletionResult("{}", "test-model", ChatTransport.SPRING_AI, 1, null));
        gateway.complete(withSchema);

        ChatCompletionRequest expected = sent ? withSchema : plain;
        verify(springAiChatClient).complete(expected, null);
        // The daily limit counts the schema tokens that are really sent.
        verify(llmUsageService).reserve(expected);
    }

    @Test
    void doesNotCallTheModelWhenTheUsageLimitBlocksIt() {
        ChatCompletionRequest request = request(Stage.REWRITE, "openai");
        LlmCallBlockedException blocked = new LlmCallBlockedException(Reason.DAILY_LIMIT_REACHED, "blocked", null);
        when(llmUsageService.reserve(request)).thenThrow(blocked);

        assertThatThrownBy(() -> gateway.complete(request)).isSameAs(blocked);
        verifyNoInteractions(httpChatClient, springAiChatClient);
    }

    @Test
    void measuresCallsAndTokensWithoutNamingTheModel() {
        when(springAiChatClient.complete(any(), isNull())).thenReturn(
                new ChatCompletionResult("{}", "test-model", ChatTransport.SPRING_AI, 1, null, new Usage(100, 20)),
                new ChatCompletionResult(null, null, ChatTransport.SPRING_AI, 1, new Failure(FailureType.IO, null, null)));

        gateway.complete(request(Stage.ANSWER, "openai"));
        gateway.complete(request(Stage.ANSWER, "openai"));

        assertThat(meterRegistry.get("queryforge.llm.call").tag("outcome", "SUCCESS").timer().count()).isEqualTo(1);
        assertThat(meterRegistry.get("queryforge.llm.call").tag("outcome", "IO").timer().count()).isEqualTo(1);
        assertThat(meterRegistry.get("queryforge.llm.tokens").tag("direction", "input").counter().count()).isEqualTo(100);
        assertThat(meterRegistry.get("queryforge.llm.tokens").tag("direction", "output").counter().count()).isEqualTo(20);
        assertThat(meterRegistry.getMeters()).flatExtracting(meter -> meter.getId().getTags()).extracting(Tag::getValue)
                .containsOnly("ANSWER", "openai", "SUCCESS", "IO", "input", "output");
    }

    private void assertSentOnceOverHttp(ChatCompletionRequest request) {
        ChatCompletionResult result = new ChatCompletionResult("{}", "test-model", ChatTransport.HTTP, 1, null);
        when(httpChatClient.complete(request)).thenReturn(result);

        assertThat(gateway.complete(request)).isSameAs(result);
        verify(httpChatClient).complete(request);
        verifyNoInteractions(springAiChatClient);
    }

    private void assertSentOnceOverSpringAi(ChatCompletionRequest request, Double topP) {
        ChatCompletionResult result = new ChatCompletionResult("{}", "test-model", ChatTransport.SPRING_AI, 1, null);
        when(springAiChatClient.complete(request, topP)).thenReturn(result);

        assertThat(gateway.complete(request)).isSameAs(result);
        verify(springAiChatClient).complete(request, topP);
        verifyNoInteractions(httpChatClient);
    }

    private ChatCompletionRequest request(Stage stage, String provider) {
        return request(stage, provider, "test-model");
    }

    private ChatCompletionRequest request(Stage stage, String provider, String model) {
        return new ChatCompletionRequest(stage, provider, model, "http://127.0.0.1", "test-key",
                "system", "user", 0.1d, 384, Duration.ofSeconds(1));
    }

    private String stageKey(Stage stage) {
        return "QUERY_FORGE_LLM_" + stage + "_CLIENT";
    }

    private RuntimeEnvService environment() {
        RuntimeEnvService environment = mock(RuntimeEnvService.class);
        when(environment.getOrDefault(anyString(), anyString()))
                .thenAnswer(call -> values.getOrDefault(call.getArgument(0), call.getArgument(1)));
        return environment;
    }
}
