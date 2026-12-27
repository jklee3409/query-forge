package io.queryforge.backend.rag.provider.chat.gateway;

import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionRequest;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult;
import io.queryforge.backend.rag.provider.environment.model.ChatModelSettings.Stage;
import io.queryforge.backend.rag.provider.environment.service.RuntimeEnvService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Locale;

@Component
@RequiredArgsConstructor
public class ChatModelGateway {

    private static final String COMMON_CLIENT_KEY = "QUERY_FORGE_LLM_CLIENT";
    private final RuntimeEnvService runtimeEnvService;
    private final HttpChatClient httpChatClient;

    public ChatCompletionResult complete(ChatCompletionRequest request) {
        requireSupportedClient(request.stage());
        return httpChatClient.complete(request);
    }

    public void requireSupportedClient(Stage stage) {
        String stageKey = "QUERY_FORGE_LLM_" + stage.name() + "_CLIENT";
        String stageClient = client(stageKey);
        if (!stageClient.isEmpty()) {
            if (!"http".equals(stageClient)) {
                throw unsupported(stageKey, stageClient);
            }
            return;
        }
        // The common key has always treated values other than Spring AI as direct HTTP.
        String commonClient = client(COMMON_CLIENT_KEY);
        if ("spring_ai".equals(commonClient) || "spring-ai".equals(commonClient)) {
            throw unsupported(COMMON_CLIENT_KEY, commonClient);
        }
    }

    private String client(String key) {
        return runtimeEnvService.getOrDefault(key, "").trim().toLowerCase(Locale.ROOT);
    }

    private IllegalStateException unsupported(String key, String client) {
        return new IllegalStateException(key + "=" + client + " is not a supported chat client; use http");
    }
}
