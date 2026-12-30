package io.queryforge.backend.rag.provider.chat.gateway;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.genai.types.Schema;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionRequest;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult.Failure;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult.FailureType;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult.Usage;
import io.queryforge.backend.rag.provider.chat.dto.ChatTransport;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

@Component
@RequiredArgsConstructor
public class HttpChatClient {

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    public ChatCompletionResult complete(ChatCompletionRequest request) {
        if (request.apiKey() == null || request.apiKey().isBlank()) {
            return failed(0, FailureType.CONFIGURATION, null, null);
        }
        HttpRequest httpRequest;
        try {
            httpRequest = request.openAi() ? openAiRequest(request) : geminiRequest(request);
        } catch (RuntimeException exception) {
            return failed(0, FailureType.CONFIGURATION, null, exception);
        }
        try {
            HttpResponse<String> response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 400) {
                return new ChatCompletionResult(null, null, ChatTransport.HTTP, 1, new Failure(
                        FailureType.HTTP_STATUS, response.statusCode(), null,
                        ProviderErrorText.excerpt(response.body(), request.apiKey())
                ));
            }
            JsonNode root = objectMapper.readTree(response.body() == null ? "{}" : response.body());
            return request.openAi() ? openAiResult(root) : geminiResult(root);
        } catch (Exception exception) {
            return failed(1, FailureType.IO, null, exception);
        }
    }

    private HttpRequest openAiRequest(ChatCompletionRequest request) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("model", request.model());
        payload.put("temperature", request.temperature());
        payload.put("max_tokens", request.maxOutputTokens());
        ObjectNode responseFormat = payload.putObject("response_format");
        if (request.responseSchema() == null) {
            responseFormat.put("type", "json_object");
        } else {
            responseFormat.put("type", "json_schema");
            responseFormat.putObject("json_schema").put("name", "json_schema").put("strict", true)
                    .set("schema", json(request.responseSchema()));
        }
        ArrayNode messages = payload.putArray("messages");
        messages.addObject().put("role", "system").put("content", request.systemPrompt());
        messages.addObject().put("role", "user").put("content", request.userPrompt());

        HttpRequest.Builder builder = jsonPost(
                URI.create(trimmedBaseUrl(request) + "/chat/completions"), payload, request.timeout()
        );
        try {
            return builder.header("Authorization", "Bearer " + request.apiKey()).build();
        } catch (IllegalArgumentException ignored) {
            // The JDK message contains the rejected header value.
            throw new IllegalArgumentException("OpenAI API key is not a valid header value");
        }
    }

    private HttpRequest geminiRequest(ChatCompletionRequest request) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.putObject("systemInstruction")
                .putArray("parts")
                .addObject()
                .put("text", request.systemPrompt());
        payload.putArray("contents")
                .addObject()
                .put("role", "user")
                .putArray("parts")
                .addObject()
                .put("text", request.userPrompt());
        ObjectNode generationConfig = payload.putObject("generationConfig");
        generationConfig.put("responseMimeType", "application/json");
        if (request.responseSchema() != null) {
            // Spring AI also reads the schema into this type, which leaves out keywords such as additionalProperties.
            generationConfig.set("responseJsonSchema", json(Schema.fromJson(request.responseSchema()).toJson()));
        }
        generationConfig.put("temperature", request.temperature());
        generationConfig.put("maxOutputTokens", request.maxOutputTokens());

        String endpoint = trimmedBaseUrl(request)
                + "/v1beta/models/"
                + URLEncoder.encode(request.model(), StandardCharsets.UTF_8)
                + ":generateContent";
        // Reject an invalid base URL before the key becomes part of the URI and its error message.
        HttpRequest.Builder builder = jsonPost(URI.create(endpoint), payload, request.timeout());
        return builder.uri(URI.create(endpoint + "?key=" + URLEncoder.encode(request.apiKey(), StandardCharsets.UTF_8)))
                .build();
    }

    private JsonNode json(String schema) {
        try {
            return objectMapper.readTree(schema);
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("response schema is not valid JSON", exception);
        }
    }

    private HttpRequest.Builder jsonPost(URI uri, ObjectNode payload, Duration timeout) {
        return HttpRequest.newBuilder()
                .uri(uri)
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload.toString()));
    }

    private ChatCompletionResult openAiResult(JsonNode root) {
        JsonNode usageNode = root.path("usage");
        Usage usage = Usage.of(usageNode.path("prompt_tokens").asLong(), usageNode.path("completion_tokens").asLong(),
                usageNode.path("total_tokens").asLong());
        JsonNode choices = root.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            return unusable(FailureType.NO_RESULT, usage);
        }
        return completed(choices.get(0).path("message").path("content").asText(""), root.path("model"), usage);
    }

    private ChatCompletionResult geminiResult(JsonNode root) {
        JsonNode usageNode = root.path("usageMetadata");
        Usage usage = Usage.of(usageNode.path("promptTokenCount").asLong(),
                usageNode.path("candidatesTokenCount").asLong(), usageNode.path("totalTokenCount").asLong());
        JsonNode candidates = root.path("candidates");
        if (!candidates.isArray() || candidates.isEmpty()) {
            return unusable(FailureType.NO_RESULT, usage);
        }
        StringBuilder text = new StringBuilder();
        for (JsonNode part : candidates.get(0).path("content").path("parts")) {
            String partText = part.path("text").asText("");
            if (!partText.isBlank()) {
                if (!text.isEmpty()) {
                    text.append('\n');
                }
                text.append(partText);
            }
        }
        return completed(text.toString().trim(), root.path("modelVersion"), usage);
    }

    private ChatCompletionResult completed(String text, JsonNode model, Usage usage) {
        if (text.isBlank()) {
            return unusable(FailureType.EMPTY_CONTENT, usage);
        }
        String responseModel = model.asText("");
        return new ChatCompletionResult(
                text, responseModel.isBlank() ? null : responseModel, ChatTransport.HTTP, 1, null, usage
        );
    }

    private ChatCompletionResult unusable(FailureType type, Usage usage) {
        return new ChatCompletionResult(null, null, ChatTransport.HTTP, 1, new Failure(type, null, null), usage);
    }

    private ChatCompletionResult failed(int httpCalls, FailureType type, Integer statusCode, Exception cause) {
        return new ChatCompletionResult(null, null, ChatTransport.HTTP, httpCalls, new Failure(type, statusCode, cause));
    }

    private String trimmedBaseUrl(ChatCompletionRequest request) {
        return request.baseUrl().replaceAll("/+$", "");
    }
}
