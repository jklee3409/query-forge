package io.queryforge.backend.rag.provider.chat.gateway;

import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionRequest;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult;
import io.queryforge.backend.rag.provider.chat.dto.ChatTransport;
import io.queryforge.backend.rag.provider.environment.model.ChatModelSettings.Stage;
import io.queryforge.backend.rag.provider.environment.service.RuntimeEnvService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ChatModelGatewayTest {

    private static final String COMMON_KEY = "QUERY_FORGE_LLM_CLIENT";
    private final Map<String, String> values = new HashMap<>();
    private final HttpChatClient httpChatClient = mock(HttpChatClient.class);
    private final ChatModelGateway gateway = new ChatModelGateway(environment(), httpChatClient);

    @ParameterizedTest
    @EnumSource(Stage.class)
    void sendsOneHttpRequestWhenNoClientIsConfigured(Stage stage) {
        assertSentOnceOverHttp(stage);
    }

    @ParameterizedTest
    @EnumSource(Stage.class)
    void stageClientTakesPrecedenceOverCommonClient(Stage stage) {
        values.put(COMMON_KEY, "spring_ai");
        values.put(stageKey(stage), " HTTP ");

        assertSentOnceOverHttp(stage);
    }

    @ParameterizedTest
    @EnumSource(Stage.class)
    void stageClientDoesNotAffectOtherStages(Stage stage) {
        for (Stage other : Stage.values()) {
            if (other != stage) {
                values.put(stageKey(other), "spring_ai");
            }
        }

        assertSentOnceOverHttp(stage);
    }

    @ParameterizedTest
    @ValueSource(strings = {"spring_ai", "spring-ai", "direct"})
    void stageClientRejectsEverythingExceptHttp(String client) {
        values.put(COMMON_KEY, "http");
        values.put("QUERY_FORGE_LLM_PLANNER_CLIENT", client);

        assertUnsupported(Stage.PLANNER, "QUERY_FORGE_LLM_PLANNER_CLIENT", client);
    }

    @ParameterizedTest
    @ValueSource(strings = {"spring_ai", "spring-ai"})
    void commonSpringAiClientIsReportedInsteadOfUsingHttp(String client) {
        values.put(COMMON_KEY, client);

        for (Stage stage : Stage.values()) {
            assertUnsupported(stage, COMMON_KEY, client);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"direct", "http", "unknown", " "})
    void otherCommonClientValuesKeepUsingHttp(String client) {
        values.put(COMMON_KEY, client);

        assertSentOnceOverHttp(Stage.ANSWER);
    }

    @Test
    void readsClientOnEveryCall() {
        assertSentOnceOverHttp(Stage.REWRITE);

        values.put("QUERY_FORGE_LLM_REWRITE_CLIENT", "spring_ai");

        assertThatThrownBy(() -> gateway.complete(request(Stage.REWRITE))).isInstanceOf(IllegalStateException.class);
    }

    private void assertSentOnceOverHttp(Stage stage) {
        ChatCompletionRequest request = request(stage);
        ChatCompletionResult result = new ChatCompletionResult("{}", "test-model", ChatTransport.HTTP, 1, null);
        when(httpChatClient.complete(request)).thenReturn(result);

        assertThat(gateway.complete(request)).isSameAs(result);
        verify(httpChatClient).complete(request);
    }

    private void assertUnsupported(Stage stage, String key, String client) {
        assertThatThrownBy(() -> gateway.complete(request(stage)))
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessage(key + "=" + client + " is not a supported chat client; use http");
        verifyNoInteractions(httpChatClient);
    }

    private ChatCompletionRequest request(Stage stage) {
        return new ChatCompletionRequest(stage, "openai", "test-model", "http://127.0.0.1", "test-key",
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
