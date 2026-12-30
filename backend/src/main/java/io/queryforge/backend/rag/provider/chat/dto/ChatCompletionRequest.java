package io.queryforge.backend.rag.provider.chat.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.queryforge.backend.rag.provider.environment.model.ChatModelSettings.Stage;

import java.time.Duration;

/** {@code responseSchema} is a JSON schema for the reply. It is null when the caller only needs some JSON object. */
public record ChatCompletionRequest(
        Stage stage,
        String provider,
        String model,
        String baseUrl,
        @JsonIgnore String apiKey,
        String systemPrompt,
        String userPrompt,
        double temperature,
        int maxOutputTokens,
        Duration timeout,
        String responseSchema
) {

    public ChatCompletionRequest(
            Stage stage, String provider, String model, String baseUrl, String apiKey, String systemPrompt,
            String userPrompt, double temperature, int maxOutputTokens, Duration timeout
    ) {
        this(stage, provider, model, baseUrl, apiKey, systemPrompt, userPrompt, temperature, maxOutputTokens, timeout, null);
    }

    public ChatCompletionRequest withoutResponseSchema() {
        return new ChatCompletionRequest(stage, provider, model, baseUrl, apiKey, systemPrompt, userPrompt,
                temperature, maxOutputTokens, timeout);
    }

    public boolean openAi() {
        return provider.startsWith("openai");
    }

    // The generated toString would expose the API key. The call log writes requests as JSON, so it is ignored there too.
    @Override
    public String toString() {
        return "ChatCompletionRequest[stage=" + stage + ", provider=" + provider + ", model=" + model + "]";
    }
}
