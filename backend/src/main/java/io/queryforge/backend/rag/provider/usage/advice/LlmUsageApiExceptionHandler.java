package io.queryforge.backend.rag.provider.usage.advice;

import io.queryforge.backend.rag.provider.usage.exception.LlmCallBlockedException;
import io.queryforge.backend.rag.provider.usage.exception.LlmCallBlockedException.Reason;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Comes before the handlers of single APIs, which may handle every exception. */
@Order(0)
@RestControllerAdvice
public class LlmUsageApiExceptionHandler {

    @ExceptionHandler(LlmCallBlockedException.class)
    public ProblemDetail handleBlockedCall(LlmCallBlockedException exception) {
        HttpStatus status = exception.getReason() == Reason.DAILY_LIMIT_REACHED
                ? HttpStatus.TOO_MANY_REQUESTS : HttpStatus.SERVICE_UNAVAILABLE;
        ProblemDetail detail = ProblemDetail.forStatusAndDetail(status, exception.getMessage());
        detail.setTitle("LLM call blocked");
        detail.setProperty("code", exception.getReason().getCode());
        return detail;
    }
}
