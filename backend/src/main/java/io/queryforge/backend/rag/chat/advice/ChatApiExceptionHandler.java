package io.queryforge.backend.rag.chat.advice;

import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import io.queryforge.backend.rag.chat.answer.exception.AnswerGenerationException;
import io.queryforge.backend.rag.chat.answer.exception.GeminiServiceUnavailableException;
import io.queryforge.backend.rag.chat.controller.RagController;
import io.queryforge.backend.rag.chat.exception.ChatUnavailableException;
import io.queryforge.backend.rag.runtime.configuration.exception.ChatDomainNotFoundException;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

/** Exception messages stay out of the response. ApplicationLayerLoggingAspect logs what the controller throws, with the trace ID of the response. */
@Order(1)
@RestControllerAdvice(assignableTypes = RagController.class)
public class ChatApiExceptionHandler {

    private static final String GEMINI_SERVICE_UNAVAILABLE_CODE = "GEMINI_SERVICE_UNAVAILABLE";
    private static final String GEMINI_SERVICE_UNAVAILABLE_MESSAGE =
            "Gemini 모델에 문제가 발생하였습니다. 잠시 후 다시 시도해주세요.";
    private static final String GEMINI_RETRY_MESSAGE =
            "Gemini 모델에 문제가 발생하였습니다. 답변을 다시 생성 중입니다";

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ProblemDetail handleInvalidRequest(MethodArgumentNotValidException exception) {
        return invalidRequest(exception.getBindingResult().getFieldErrors().stream()
                .map(error -> new InvalidField(error.getField(), error.getDefaultMessage()))
                .sorted(Comparator.comparing(InvalidField::field))
                .toList());
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ProblemDetail handleUnreadableRequest(HttpMessageNotReadableException exception) {
        if (exception.getCause() instanceof MismatchedInputException mismatch && !mismatch.getPath().isEmpty()) {
            String field = mismatch.getPath().stream()
                    .map(JsonMappingException.Reference::getFieldName)
                    .collect(Collectors.joining("."));
            return invalidRequest(List.of(new InvalidField(field, "값의 형식이 올바르지 않습니다.")));
        }
        return problem(HttpStatus.BAD_REQUEST, "Invalid request", "malformed_request",
                "요청 본문을 JSON으로 읽을 수 없습니다.");
    }

    @ExceptionHandler(ChatDomainNotFoundException.class)
    public ProblemDetail handleUnknownDomain(ChatDomainNotFoundException exception) {
        return problem(HttpStatus.NOT_FOUND, "Chat domain not found", "chat_domain_not_found",
                "도메인을 찾을 수 없습니다.");
    }

    @ExceptionHandler(ChatUnavailableException.class)
    public ProblemDetail handleUnavailableChat(ChatUnavailableException exception) {
        ProblemDetail detail = problem(HttpStatus.CONFLICT, "Chat unavailable",
                exception.getReason().getCode(), exception.getReason().getMessage());
        if (!exception.getBlockingReasons().isEmpty()) {
            detail.setProperty("blockingReasons", exception.getBlockingReasons());
        }
        return detail;
    }

    @ExceptionHandler(GeminiServiceUnavailableException.class)
    public ProblemDetail handleGeminiServiceUnavailable(GeminiServiceUnavailableException exception) {
        ProblemDetail detail = ProblemDetail.forStatusAndDetail(
                HttpStatus.SERVICE_UNAVAILABLE, GEMINI_SERVICE_UNAVAILABLE_MESSAGE);
        detail.setTitle("Gemini service unavailable");
        detail.setProperty("errorCode", GEMINI_SERVICE_UNAVAILABLE_CODE);
        detail.setProperty("retryable", true);
        detail.setProperty("retryMessage", GEMINI_RETRY_MESSAGE);
        detail.setProperty("provider", "gemini");
        detail.setProperty("model", exception.modelName());
        detail.setProperty("statusCode", exception.statusCode());
        detail.setProperty("attempts", exception.attempts());
        return detail;
    }

    @ExceptionHandler(AnswerGenerationException.class)
    public ProblemDetail handleAnswerFailure(AnswerGenerationException exception) {
        return problem(HttpStatus.BAD_GATEWAY, "Answer generation failed", "answer_generation_failed",
                "답변 모델에서 답을 받지 못했습니다. 잠시 후 다시 시도해 주세요.");
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> handleUnexpectedFailure(Exception exception) {
        // Spring's own request errors, such as an unsupported content type, already know their status.
        if (exception instanceof ErrorResponse response) {
            return ResponseEntity.status(response.getStatusCode()).headers(response.getHeaders()).body(response.getBody());
        }
        return ResponseEntity.internalServerError().body(problem(HttpStatus.INTERNAL_SERVER_ERROR,
                "Chat failed", "chat_failed", "질문을 처리하지 못했습니다. 잠시 후 다시 시도해 주세요."));
    }

    private ProblemDetail invalidRequest(List<InvalidField> errors) {
        ProblemDetail detail = problem(HttpStatus.BAD_REQUEST, "Invalid request", "invalid_request",
                "요청 값을 확인해 주세요.");
        detail.setProperty("errors", errors);
        return detail;
    }

    private ProblemDetail problem(HttpStatus status, String title, String code, String message) {
        ProblemDetail detail = ProblemDetail.forStatusAndDetail(status, message);
        detail.setTitle(title);
        detail.setProperty("code", code);
        return detail;
    }

    private record InvalidField(String field, String message) {
    }
}
