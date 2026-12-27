package io.queryforge.backend.rag.chat.answer.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.queryforge.backend.rag.chat.answer.dto.ChatAnswerDtos.GeneratedAnswer;
import io.queryforge.backend.rag.chat.answer.exception.GeminiServiceUnavailableException;
import io.queryforge.backend.rag.chat.answer.prompt.AnswerPrompt;
import io.queryforge.backend.rag.chat.answer.prompt.AnswerResponseParser;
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
import java.util.List;
import java.util.Optional;

@Component
public class ChatAnswerService {

    private static final int GEMINI_SERVICE_UNAVAILABLE_STATUS = 503;
    private static final int GEMINI_MAX_ATTEMPTS = 2;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(60);
    private final RuntimeEnvService runtimeEnvService;
    private final SpringAiChatGateway springAiChatGateway;
    private final HttpChatClient httpChatClient;
    private final AnswerPrompt prompt;
    private final AnswerResponseParser responseParser;

    @Autowired
    public ChatAnswerService(
            ObjectMapper objectMapper,
            RuntimeEnvService runtimeEnvService,
            SpringAiChatGateway springAiChatGateway
    ) {
        this.runtimeEnvService = runtimeEnvService;
        this.springAiChatGateway = springAiChatGateway;
        this.httpChatClient = new HttpChatClient(objectMapper);
        this.prompt = new AnswerPrompt(objectMapper);
        this.responseParser = new AnswerResponseParser(objectMapper);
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
                        AnswerPrompt.SYSTEM_PROMPT,
                        prompt.userPrompt(rawQuery, finalQuery, domainDisplayName, retrievedDocs)
                )
                .map(content -> responseParser.parse(content, model, retrievedDocs));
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
                AnswerPrompt.SYSTEM_PROMPT,
                prompt.userPrompt(rawQuery, finalQuery, domainDisplayName, retrievedDocs),
                0.1d,
                settings.maxOutputTokens(),
                REQUEST_TIMEOUT
        );
        ChatCompletionResult result = openAi ? httpChatClient.complete(request) : completeGeminiWithRetry(request);
        if (!result.succeeded()) {
            throw answerFailure(result.failure(), openAi);
        }
        return responseParser.parse(result.text(), settings.model(), retrievedDocs);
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
}
