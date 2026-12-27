package io.queryforge.backend.rag.chat.answer.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.queryforge.backend.rag.chat.answer.dto.ChatAnswerDtos.GeneratedAnswer;
import io.queryforge.backend.rag.chat.answer.exception.GeminiServiceUnavailableException;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionRequest;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult.Failure;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult.FailureType;
import io.queryforge.backend.rag.provider.chat.gateway.HttpChatClient;
import io.queryforge.backend.rag.provider.environment.model.ChatModelSettings;
import io.queryforge.backend.rag.provider.environment.model.ChatModelSettings.Stage;
import io.queryforge.backend.rag.provider.environment.service.RuntimeEnvService;
import io.queryforge.backend.rag.provider.springai.gateway.SpringAiChatGateway;
import io.queryforge.backend.rag.retrieval.candidate.model.RetrievalDoc;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Component
public class ChatAnswerService {

    private static final String SYSTEM_PROMPT = """
            You are the answer-generation stage of a domain-scoped technical-document RAG system.
            Use only the provided context chunks.
            Respond in the user's query language.
            If the context is insufficient, say that clearly and do not invent APIs, behavior, versions, or configuration.
            Return strict JSON with this shape:
            {
              "answer": "final user-facing answer",
              "used_document_ids": ["document id"],
              "used_chunk_ids": ["chunk id"]
            }
            The cited ids must come only from the provided context.
            """;
    private static final int MAX_CONTEXT_CHUNKS = 6;
    private static final int MAX_CHUNK_TEXT_LENGTH = 1400;
    private static final int GEMINI_SERVICE_UNAVAILABLE_STATUS = 503;
    private static final int GEMINI_MAX_ATTEMPTS = 2;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(60);
    private final ObjectMapper objectMapper;
    private final RuntimeEnvService runtimeEnvService;
    private final SpringAiChatGateway springAiChatGateway;
    private final HttpChatClient httpChatClient;

    @Autowired
    public ChatAnswerService(
            ObjectMapper objectMapper,
            RuntimeEnvService runtimeEnvService,
            SpringAiChatGateway springAiChatGateway
    ) {
        this.objectMapper = objectMapper;
        this.runtimeEnvService = runtimeEnvService;
        this.springAiChatGateway = springAiChatGateway;
        this.httpChatClient = new HttpChatClient(objectMapper);
    }

    public ChatAnswerService(ObjectMapper objectMapper, RuntimeEnvService runtimeEnvService) {
        this(objectMapper, runtimeEnvService, null);
    }

    public GeneratedAnswer generateAnswer(
            String rawQuery,
            String finalQuery,
            String domainDisplayName,
            List<RetrievalDoc> retrievedDocs
    ) {
        String provider = ChatModelSettings.provider(runtimeEnvService);
        Optional<GeneratedAnswer> springAiAnswer = requestSpringAiAnswer(
                provider,
                rawQuery,
                finalQuery,
                domainDisplayName,
                retrievedDocs
        );
        if (springAiAnswer.isPresent()) {
            return springAiAnswer.get();
        }
        return requestAnswer(provider, rawQuery, finalQuery, domainDisplayName, retrievedDocs);
    }

    private Optional<GeneratedAnswer> requestSpringAiAnswer(
            String provider,
            String rawQuery,
            String finalQuery,
            String domainDisplayName,
            List<RetrievalDoc> retrievedDocs
    ) {
        if (springAiChatGateway == null) {
            return Optional.empty();
        }
        String model = ChatModelSettings.springAiModelLabel(runtimeEnvService, Stage.ANSWER, provider);
        return springAiChatGateway.completeJson(
                        provider,
                        SYSTEM_PROMPT,
                        buildUserPrompt(rawQuery, finalQuery, domainDisplayName, retrievedDocs)
                )
                .map(content -> parseAnswerPayload(content, model, retrievedDocs));
    }

    private GeneratedAnswer requestAnswer(
            String provider,
            String rawQuery,
            String finalQuery,
            String domainDisplayName,
            List<RetrievalDoc> retrievedDocs
    ) {
        boolean openAi = provider.startsWith("openai");
        ChatModelSettings settings = ChatModelSettings.direct(runtimeEnvService, Stage.ANSWER, openAi);
        ChatCompletionRequest request = new ChatCompletionRequest(
                Stage.ANSWER,
                provider,
                settings.model(),
                settings.baseUrl(),
                ChatModelSettings.apiKey(runtimeEnvService, openAi),
                SYSTEM_PROMPT,
                buildUserPrompt(rawQuery, finalQuery, domainDisplayName, retrievedDocs),
                0.1d,
                settings.maxOutputTokens(),
                REQUEST_TIMEOUT
        );
        ChatCompletionResult result = openAi ? httpChatClient.complete(request) : completeGeminiWithRetry(request);
        if (!result.succeeded()) {
            throw answerFailure(result.failure(), openAi);
        }
        return parseAnswerPayload(result.text(), settings.model(), retrievedDocs);
    }

    private ChatCompletionResult completeGeminiWithRetry(ChatCompletionRequest request) {
        ChatCompletionResult result = httpChatClient.complete(request);
        for (int attempt = 1; attempt < GEMINI_MAX_ATTEMPTS && isServiceUnavailable(result); attempt++) {
            result = httpChatClient.complete(request);
        }
        if (isServiceUnavailable(result)) {
            throw new GeminiServiceUnavailableException(
                    request.model(), GEMINI_SERVICE_UNAVAILABLE_STATUS, GEMINI_MAX_ATTEMPTS
            );
        }
        return result;
    }

    private boolean isServiceUnavailable(ChatCompletionResult result) {
        return !result.succeeded()
                && result.failure().type() == FailureType.HTTP_STATUS
                && result.failure().statusCode() == GEMINI_SERVICE_UNAVAILABLE_STATUS;
    }

    private IllegalStateException answerFailure(Failure failure, boolean openAi) {
        if (failure.cause() != null) {
            return new IllegalStateException("chat answer generation failed", failure.cause());
        }
        return new IllegalStateException(switch (failure.type()) {
            case CONFIGURATION -> "chat answer generation is not configured: missing "
                    + (openAi ? "OpenAI" : "Gemini") + " API key";
            case HTTP_STATUS -> "chat answer generation failed with status: " + failure.statusCode();
            case IO -> "chat answer generation failed";
            case NO_RESULT -> openAi
                    ? "chat answer generation returned no choices" : "chat answer generation returned empty content";
            case EMPTY_CONTENT -> "chat answer generation returned empty content";
        });
    }

    private String buildUserPrompt(
            String rawQuery,
            String finalQuery,
            String domainDisplayName,
            List<RetrievalDoc> retrievedDocs
    ) {
        try {
            ObjectNode payload = objectMapper.createObjectNode();
            payload.put("raw_query", safeTrim(rawQuery));
            payload.put("final_query", safeTrim(finalQuery));
            payload.put("query_language", looksKorean(rawQuery) ? "ko" : "en");
            payload.put("technical_domain", safeTrim(domainDisplayName));
            payload.put("context_chunk_count", Math.min(MAX_CONTEXT_CHUNKS, retrievedDocs.size()));
            payload.set("context_chunks", contextChunks(retrievedDocs));
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(payload);
        } catch (Exception exception) {
            throw new IllegalStateException("failed to build chat answer prompt", exception);
        }
    }

    private ArrayNode contextChunks(List<RetrievalDoc> retrievedDocs) {
        ArrayNode rows = objectMapper.createArrayNode();
        for (int index = 0; index < Math.min(MAX_CONTEXT_CHUNKS, retrievedDocs.size()); index++) {
            RetrievalDoc row = retrievedDocs.get(index);
            ObjectNode item = rows.addObject();
            item.put("rank", index + 1);
            item.put("document_id", safeTrim(row.documentId()));
            item.put("chunk_id", safeTrim(row.chunkId()));
            item.put("score", row.score());
            item.put("chunk_text", compactChunkText(row.chunkText()));
        }
        return rows;
    }

    private GeneratedAnswer parseAnswerPayload(String rawContent, String modelName, List<RetrievalDoc> retrievedDocs) {
        if (rawContent == null || rawContent.isBlank()) {
            throw new IllegalStateException("chat answer generation returned empty content");
        }
        JsonNode root = readJsonObject(unwrapJsonCodeFence(rawContent));
        String answer = normalizeWhitespace(firstNonBlank(
                root.path("answer").asText(""),
                root.path("final_answer").asText(""),
                root.path("answer_text").asText("")
        ));
        if (answer.isBlank()) {
            throw new IllegalStateException("chat answer generation returned empty answer");
        }
        Map<String, String> chunkToDoc = new LinkedHashMap<>();
        LinkedHashSet<String> allowedDocIds = new LinkedHashSet<>();
        LinkedHashSet<String> allowedChunkIds = new LinkedHashSet<>();
        List<String> fallbackDocIds = new ArrayList<>();
        List<String> fallbackChunkIds = new ArrayList<>();
        for (RetrievalDoc row : retrievedDocs) {
            String chunkId = safeTrim(row.chunkId());
            String documentId = safeTrim(row.documentId());
            if (!chunkId.isBlank()) {
                allowedChunkIds.add(chunkId);
                fallbackChunkIds.add(chunkId);
                chunkToDoc.put(chunkId, documentId);
            }
            if (!documentId.isBlank()) {
                allowedDocIds.add(documentId);
                fallbackDocIds.add(documentId);
            }
        }

        List<String> citedChunkIds = filterAllowedIds(root.path("used_chunk_ids"), allowedChunkIds, fallbackChunkIds);
        List<String> citedDocumentIds = filterAllowedIds(root.path("used_document_ids"), allowedDocIds, fallbackDocIds);
        if (citedDocumentIds.isEmpty() && !citedChunkIds.isEmpty()) {
            LinkedHashSet<String> derived = new LinkedHashSet<>();
            for (String chunkId : citedChunkIds) {
                String documentId = chunkToDoc.get(chunkId);
                if (documentId != null && !documentId.isBlank()) {
                    derived.add(documentId);
                }
            }
            citedDocumentIds = List.copyOf(derived);
        }
        return new GeneratedAnswer(answer, citedDocumentIds, citedChunkIds, modelName);
    }

    private List<String> filterAllowedIds(JsonNode value, LinkedHashSet<String> allowedIds, List<String> fallbackIds) {
        LinkedHashSet<String> rows = new LinkedHashSet<>();
        if (value.isArray()) {
            for (JsonNode item : value) {
                String normalized = safeTrim(item.asText(""));
                if (!normalized.isBlank() && allowedIds.contains(normalized)) {
                    rows.add(normalized);
                }
            }
        }
        if (!rows.isEmpty()) {
            return List.copyOf(rows);
        }
        for (String fallbackId : fallbackIds) {
            String normalized = safeTrim(fallbackId);
            if (!normalized.isBlank() && allowedIds.contains(normalized)) {
                rows.add(normalized);
            }
            if (rows.size() >= 2) {
                break;
            }
        }
        return List.copyOf(rows);
    }

    private JsonNode readJsonObject(String raw) {
        try {
            return objectMapper.readTree(raw);
        } catch (Exception ignored) {
            int first = raw.indexOf('{');
            int last = raw.lastIndexOf('}');
            if (first >= 0 && last > first) {
                String trimmed = raw.substring(first, last + 1);
                try {
                    return objectMapper.readTree(trimmed);
                } catch (Exception ignoredAgain) {
                    throw new IllegalStateException("chat answer generation returned invalid json");
                }
            }
            throw new IllegalStateException("chat answer generation returned invalid json");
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

    private String compactChunkText(String value) {
        String normalized = normalizeWhitespace(value);
        if (normalized.length() <= MAX_CHUNK_TEXT_LENGTH) {
            return normalized;
        }
        return normalized.substring(0, MAX_CHUNK_TEXT_LENGTH).trim() + "...";
    }

    private String safeTrim(String value) {
        return value == null ? "" : value.trim();
    }

    private String normalizeWhitespace(String value) {
        if (value == null) {
            return "";
        }
        return value.replaceAll("\\s+", " ").trim();
    }

    private boolean looksKorean(String value) {
        return value != null && value.matches(".*\\p{IsHangul}.*");
    }

    private String firstNonBlank(String... values) {
        if (values == null || values.length == 0) {
            return "";
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return "";
    }
}
