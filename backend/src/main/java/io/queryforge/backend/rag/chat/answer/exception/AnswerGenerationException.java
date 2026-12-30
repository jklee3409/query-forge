package io.queryforge.backend.rag.chat.answer.exception;

/** The answer model was called but did not return a usable answer. */
public class AnswerGenerationException extends IllegalStateException {

    public AnswerGenerationException(String message) {
        super(message);
    }

    public AnswerGenerationException(String message, Throwable cause) {
        super(message, cause);
    }
}
