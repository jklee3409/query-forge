package io.queryforge.backend.rag.provider.chat.dto;

import io.queryforge.backend.rag.provider.environment.model.ChatModelSettings.Stage;

import java.time.Duration;

public record ChatCompletionRequest(
        Stage stage,
        String provider,
        String model,
        String baseUrl,
        String apiKey,
        String systemPrompt,
        String userPrompt,
        double temperature,
        int maxOutputTokens,
        Duration timeout
) {

    public boolean openAi() {
        return provider.startsWith("openai");
    }

    // The generated toString would expose the API key.
    @Override
    public String toString() {
        return "ChatCompletionRequest[stage=" + stage + ", provider=" + provider + ", model=" + model + "]";
    }
}
