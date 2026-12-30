package io.queryforge.backend.rag.chat.answer.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.queryforge.backend.rag.chat.answer.dto.ChatAnswerDtos.GeneratedAnswer;
import io.queryforge.backend.rag.chat.answer.exception.AnswerGenerationException;
import io.queryforge.backend.rag.chat.answer.exception.GeminiServiceUnavailableException;
import io.queryforge.backend.rag.chat.answer.prompt.AnswerPrompt;
import io.queryforge.backend.rag.chat.answer.prompt.AnswerResponseParser;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionRequest;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult.Failure;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult.FailureType;
import io.queryforge.backend.rag.provider.chat.gateway.ChatModelGateway;
import io.queryforge.backend.rag.provider.environment.model.ChatModelSettings;
import io.queryforge.backend.rag.provider.environment.model.ChatModelSettings.Stage;
import io.queryforge.backend.rag.provider.environment.service.RuntimeEnvService;
import io.queryforge.backend.rag.retrieval.candidate.model.RetrievalDoc;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

@Component
public class ChatAnswerService {

    private static final int GEMINI_SERVICE_UNAVAILABLE_STATUS = 503;
    private static final int GEMINI_MAX_ATTEMPTS = 2;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(60);
    private final RuntimeEnvService runtimeEnvService;
    private final ChatModelGateway chatModelGateway;
    private final AnswerPrompt prompt;
    private final AnswerResponseParser responseParser;

    public ChatAnswerService(
            ObjectMapper objectMapper,
            RuntimeEnvService runtimeEnvService,
            ChatModelGateway chatModelGateway
    ) {
        this.runtimeEnvService = runtimeEnvService;
        this.chatModelGateway = chatModelGateway;
        this.prompt = new AnswerPrompt(objectMapper);
        this.responseParser = new AnswerResponseParser(objectMapper);
    }

    public GeneratedAnswer generateAnswer(
            String rawQuery,
            String finalQuery,
            String domainDisplayName,
            List<RetrievalDoc> retrievedDocs
    ) {
        String provider = ChatModelSettings.provider(runtimeEnvService);
        boolean openAi = provider.startsWith("openai");
        ChatModelSettings settings = ChatModelSettings.direct(runtimeEnvService, Stage.ANSWER, openAi);
        ChatCompletionRequest request = new ChatCompletionRequest(
                Stage.ANSWER,
                provider,
                settings.model(),
                settings.baseUrl(),
                ChatModelSettings.apiKey(runtimeEnvService, openAi),
                AnswerPrompt.SYSTEM_PROMPT,
                prompt.userPrompt(rawQuery, finalQuery, domainDisplayName, retrievedDocs),
                0.1d,
                settings.maxOutputTokens(),
                REQUEST_TIMEOUT
        );
        ChatCompletionResult result = openAi ? chatModelGateway.complete(request) : completeGeminiWithRetry(request);
        if (!result.succeeded()) {
            throw answerFailure(result.failure(), openAi);
        }
        return responseParser.parse(result.text(), settings.model(), retrievedDocs);
    }

    private ChatCompletionResult completeGeminiWithRetry(ChatCompletionRequest request) {
        ChatCompletionResult result = chatModelGateway.complete(request);
        for (int attempt = 1; attempt < GEMINI_MAX_ATTEMPTS && isServiceUnavailable(result); attempt++) {
            result = chatModelGateway.complete(request);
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
        String message = switch (failure.type()) {
            case CONFIGURATION -> failure.cause() != null
                    ? "chat answer generation failed"
                    : "chat answer generation is not configured: missing "
                    + (openAi ? "OpenAI" : "Gemini") + " API key";
            case HTTP_STATUS -> "chat answer generation failed with status: " + failure.statusCode();
            case IO -> "chat answer generation failed";
            case NO_RESULT -> openAi
                    ? "chat answer generation returned no choices" : "chat answer generation returned empty content";
            case EMPTY_CONTENT -> "chat answer generation returned empty content";
        };
        if (failure.type() == FailureType.CONFIGURATION) {
            return new IllegalStateException(message, failure.cause());
        }
        // The stack trace is logged, and an error from the provider can repeat the API key or the prompt.
        // ChatModelGateway has already logged a cleaned version of it.
        return failure.type() == FailureType.IO
                ? new AnswerGenerationException(message, failure.cause())
                : new AnswerGenerationException(message);
    }
}
