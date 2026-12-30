package io.queryforge.backend.rag.web.advice;

import io.queryforge.backend.rag.eval.retrieval.exception.RagRetrievalEvalException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice(basePackages = "io.queryforge.backend.rag")
public class RagApiExceptionHandler {

    @ExceptionHandler(RagRetrievalEvalException.class)
    public ProblemDetail handleRagRetrievalEval(RagRetrievalEvalException exception) {
        ProblemDetail detail = problem(HttpStatus.BAD_REQUEST, "Retrieval eval request rejected", exception.getMessage());
        detail.setProperty("code", exception.code());
        return detail;
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ProblemDetail handleIllegalArgument(IllegalArgumentException exception) {
        return problem(HttpStatus.BAD_REQUEST, "Invalid request", exception.getMessage());
    }

    @ExceptionHandler(IllegalStateException.class)
    public ProblemDetail handleIllegalState(IllegalStateException exception) {
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "Pipeline error", exception.getMessage());
    }

    private ProblemDetail problem(HttpStatus status, String title, String message) {
        ProblemDetail detail = ProblemDetail.forStatusAndDetail(status, message);
        detail.setTitle(title);
        return detail;
    }
}
