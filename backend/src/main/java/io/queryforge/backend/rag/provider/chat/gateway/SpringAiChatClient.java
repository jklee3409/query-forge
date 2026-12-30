package io.queryforge.backend.rag.provider.chat.gateway;

import com.google.genai.Client;
import com.google.genai.errors.ApiException;
import com.google.genai.types.ClientOptions;
import com.google.genai.types.HttpOptions;
import com.google.genai.types.HttpRetryOptions;
import com.openai.errors.OpenAIServiceException;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionRequest;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult.Failure;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult.FailureType;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult.Usage;
import io.queryforge.backend.rag.provider.chat.dto.ChatTransport;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.BufferedSink;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.google.genai.GoogleGenAiChatModel;
import org.springframework.ai.google.genai.GoogleGenAiChatOptions;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.retry.RetryTemplate;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

@Component
public class SpringAiChatClient {

    private static final int CONNECT_TIMEOUT_SECONDS = 10;
    private static final int MAX_CACHED_CLIENTS = 8;
    private final Map<ClientKey, ChatClient> clients = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<ClientKey, ChatClient> eldest) {
            return size() > MAX_CACHED_CLIENTS;
        }
    };

    /**
     * Sends the request once. Spring AI sends topP 1.0 to Gemini when it is unset, so Gemini requests need
     * the model's own default in {@code geminiTopP}; OpenAI requests ignore it.
     */
    public ChatCompletionResult complete(ChatCompletionRequest request, Double geminiTopP) {
        if (request.apiKey() == null || request.apiKey().isBlank()) {
            return failed(0, FailureType.CONFIGURATION, null, null);
        }
        ChatClient client;
        try {
            client = client(request);
        } catch (RuntimeException exception) {
            return failed(0, FailureType.CONFIGURATION, null, exception);
        }
        try {
            ChatResponse response = client.prompt()
                    .system(request.systemPrompt())
                    .user(request.userPrompt())
                    .options(request.openAi() ? openAiOptions(request) : geminiOptions(request, geminiTopP))
                    .call()
                    .chatResponse();
            return result(response, request.openAi());
        } catch (RuntimeException exception) {
            // Spring AI throws this for a Gemini candidate without parts, such as one stopped by a safety filter.
            if (!request.openAi() && exception instanceof NoSuchElementException) {
                return failed(1, FailureType.EMPTY_CONTENT, null, exception);
            }
            Integer statusCode = statusCode(exception);
            if (statusCode == null) {
                return failed(1, FailureType.IO, null, exception);
            }
            return new ChatCompletionResult(null, null, ChatTransport.SPRING_AI, 1, new Failure(
                    FailureType.HTTP_STATUS, statusCode, exception,
                    ProviderErrorText.excerpt(providerError(exception), request.apiKey())
            ));
        }
    }

    private ChatClient client(ChatCompletionRequest request) {
        String baseUrl = request.baseUrl().replaceAll("/+$", "");
        if (HttpUrl.parse(baseUrl) == null) {
            throw new IllegalArgumentException("chat model base URL is not a valid HTTP URL");
        }
        // OkHttp puts a rejected header value, here the key, in its exception message.
        if (!request.apiKey().chars().allMatch(character -> character > ' ' && character < 0x7f)) {
            throw new IllegalArgumentException("chat model API key is not a valid header value");
        }
        ClientKey key = new ClientKey(request.openAi(), baseUrl, request.apiKey(), request.timeout());
        synchronized (clients) {
            return clients.computeIfAbsent(key, ignored -> ChatClient.create(
                    key.openAi() ? openAiModel(key) : geminiModel(key)
            ));
        }
    }

    private OpenAiChatModel openAiModel(ClientKey key) {
        return OpenAiChatModel.builder()
                .options(OpenAiChatOptions.builder()
                        .baseUrl(key.baseUrl())
                        .apiKey(key.apiKey())
                        .timeout(key.timeout())
                        .maxRetries(0)
                        .build())
                .httpClientBuilderCustomizer(builder -> builder.interceptor(SpringAiChatClient::sendOnce))
                .build();
    }

    private GoogleGenAiChatModel geminiModel(ClientKey key) {
        Client client = Client.builder()
                .vertexAI(false)
                .apiKey(key.apiKey())
                .clientOptions(ClientOptions.builder()
                        // The SDK ignores HttpOptions.timeout when it is given its own HTTP client.
                        .customHttpClient(new OkHttpClient.Builder()
                                .callTimeout(key.timeout())
                                .readTimeout(Duration.ZERO)
                                .writeTimeout(Duration.ZERO)
                                .followRedirects(false)
                                .addInterceptor(SpringAiChatClient::sendOnce)
                                .build())
                        .build())
                .httpOptions(HttpOptions.builder()
                        .baseUrl(key.baseUrl())
                        // A non-zero initial delay is waited out even after the last attempt.
                        .retryOptions(HttpRetryOptions.builder().attempts(1).initialDelay(0.0).build())
                        .build())
                .build();
        return GoogleGenAiChatModel.builder()
                .genAiClient(client)
                .options(GoogleGenAiChatOptions.builder().build())
                .retryTemplate(new RetryTemplate(RetryPolicy.withMaxRetries(0)))
                .build();
    }

    private ChatOptions.Builder<?> openAiOptions(ChatCompletionRequest request) {
        OpenAiChatOptions.Builder options = OpenAiChatOptions.builder()
                .model(request.model())
                .temperature(request.temperature())
                .maxTokens(request.maxOutputTokens())
                .responseFormat(OpenAiChatModel.ResponseFormat.builder()
                        .type(OpenAiChatModel.ResponseFormat.Type.JSON_OBJECT)
                        .build());
        return request.responseSchema() == null ? options : options.outputSchema(request.responseSchema());
    }

    private ChatOptions.Builder<?> geminiOptions(ChatCompletionRequest request, Double topP) {
        GoogleGenAiChatOptions.Builder options = GoogleGenAiChatOptions.builder()
                .model(request.model())
                .temperature(request.temperature())
                .topP(topP)
                .maxOutputTokens(request.maxOutputTokens())
                .responseMimeType("application/json");
        // Setting a null schema would also reset the MIME type.
        return request.responseSchema() == null ? options : options.outputSchema(request.responseSchema());
    }

    private ChatCompletionResult result(ChatResponse response, boolean openAi) {
        Usage usage = response == null ? null : usage(response.getMetadata().getUsage());
        if (response == null || response.getResult() == null) {
            return unusable(FailureType.NO_RESULT, usage);
        }
        // Spring AI returns one generation per Gemini content part.
        String text = openAi
                ? Objects.requireNonNullElse(response.getResult().getOutput().getText(), "")
                : response.getResults().stream()
                .map(Generation::getOutput)
                .map(output -> Objects.requireNonNullElse(output.getText(), ""))
                .filter(part -> !part.isBlank())
                .collect(Collectors.joining("\n"))
                .trim();
        if (text.isBlank()) {
            return unusable(FailureType.EMPTY_CONTENT, usage);
        }
        String model = response.getMetadata().getModel();
        return new ChatCompletionResult(
                text, model == null || model.isBlank() ? null : model, ChatTransport.SPRING_AI, 1, null, usage
        );
    }

    private Usage usage(org.springframework.ai.chat.metadata.Usage usage) {
        return usage == null ? null
                : Usage.of(tokens(usage.getPromptTokens()), tokens(usage.getCompletionTokens()), tokens(usage.getTotalTokens()));
    }

    private long tokens(Integer count) {
        return count == null ? 0 : count;
    }

    private ChatCompletionResult unusable(FailureType type, Usage usage) {
        return new ChatCompletionResult(null, null, ChatTransport.SPRING_AI, 1, new Failure(type, null, null), usage);
    }

    private Integer statusCode(Throwable exception) {
        for (Throwable current = exception; current != null; current = current.getCause()) {
            if (current instanceof OpenAIServiceException openAi) {
                return openAi.statusCode();
            }
            if (current instanceof ApiException gemini) {
                return gemini.code();
            }
        }
        return null;
    }

    private String providerError(Throwable exception) {
        for (Throwable current = exception; current != null; current = current.getCause()) {
            if (current instanceof OpenAIServiceException openAi) {
                return String.valueOf(openAi.body());
            }
            if (current instanceof ApiException gemini) {
                return gemini.status() + ": " + gemini.message();
            }
        }
        return null;
    }

    private ChatCompletionResult failed(int httpCalls, FailureType type, Integer statusCode, Exception cause) {
        return new ChatCompletionResult(
                null, null, ChatTransport.SPRING_AI, httpCalls, new Failure(type, statusCode, cause)
        );
    }

    // OkHttp repeats some requests on its own, such as a 503 with "Retry-After: 0", unless the body is one-shot.
    private static Response sendOnce(Interceptor.Chain chain) throws IOException {
        Request request = chain.request();
        return chain.withConnectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .proceed(request.newBuilder()
                        .method(request.method(), new OneShotBody(request.body()))
                        .build());
    }

    private static final class OneShotBody extends RequestBody {

        private final RequestBody delegate;

        private OneShotBody(RequestBody delegate) {
            this.delegate = delegate;
        }

        @Override
        public MediaType contentType() {
            return delegate.contentType();
        }

        @Override
        public long contentLength() throws IOException {
            return delegate.contentLength();
        }

        @Override
        public void writeTo(BufferedSink sink) throws IOException {
            delegate.writeTo(sink);
        }

        @Override
        public boolean isOneShot() {
            return true;
        }
    }

    private record ClientKey(boolean openAi, String baseUrl, String apiKey, Duration timeout) {

        // The generated toString would expose the API key.
        @Override
        public String toString() {
            return "ClientKey[openAi=" + openAi + "]";
        }
    }
}
