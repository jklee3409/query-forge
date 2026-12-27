package io.queryforge.backend.rag.provider.chat.dto;

public record ChatCompletionResult(
        String text,
        String responseModel,
        ChatTransport transport,
        int httpCalls,
        Failure failure
) {

    public boolean succeeded() {
        return failure == null;
    }

    public enum FailureType {
        CONFIGURATION, HTTP_STATUS, IO, NO_RESULT, EMPTY_CONTENT
    }

    public record Failure(FailureType type, Integer statusCode, Exception cause) {
    }
}
