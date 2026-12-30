package io.queryforge.backend.rag.provider.chat.dto;

public record ChatCompletionResult(
        String text,
        String responseModel,
        ChatTransport transport,
        int httpCalls,
        Failure failure,
        Usage usage
) {

    public ChatCompletionResult(
            String text, String responseModel, ChatTransport transport, int httpCalls, Failure failure
    ) {
        this(text, responseModel, transport, httpCalls, failure, null);
    }

    public boolean succeeded() {
        return failure == null;
    }

    /** Tokens reported by the provider. A failed result has them too when the response had no usable text. */
    public record Usage(long inputTokens, long outputTokens) {

        /** Returns null when nothing was reported. Gemini bills thinking tokens as output but only adds them to the total. */
        public static Usage of(long inputTokens, long outputTokens, long totalTokens) {
            long output = Math.max(outputTokens, totalTokens - inputTokens);
            return inputTokens <= 0 && output <= 0 ? null : new Usage(inputTokens, output);
        }
    }

    public enum FailureType {
        CONFIGURATION, HTTP_STATUS, IO, NO_RESULT, EMPTY_CONTENT
    }

    /** {@code providerError} is a shortened error from the provider without the API key. It is only for logs. */
    public record Failure(FailureType type, Integer statusCode, Exception cause, String providerError) {

        public Failure(FailureType type, Integer statusCode, Exception cause) {
            this(type, statusCode, cause, null);
        }
    }
}
