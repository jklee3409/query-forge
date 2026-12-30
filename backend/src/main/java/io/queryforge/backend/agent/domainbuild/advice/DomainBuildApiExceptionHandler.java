package io.queryforge.backend.agent.domainbuild.advice;

import io.queryforge.backend.agent.analysis.exception.AnalysisException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice(basePackages = "io.queryforge.backend.agent.domainbuild")
public class DomainBuildApiExceptionHandler {

    @ExceptionHandler(AnalysisException.class)
    public ProblemDetail handleBuildProblem(AnalysisException exception) {
        HttpStatus status = switch (exception.code()) {
            case NOT_FOUND -> HttpStatus.NOT_FOUND;
            case CONFLICT -> HttpStatus.CONFLICT;
            case INVALID_ARGUMENT, NOT_COMPARABLE -> HttpStatus.BAD_REQUEST;
            case UNAVAILABLE -> HttpStatus.SERVICE_UNAVAILABLE;
        };
        return problem(status, exception.code().value(), exception.getMessage());
    }

    /** The existing run and job services refuse a request this way, for example when a setting is out of range. */
    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
    public ProblemDetail handleRefusedStep(RuntimeException exception) {
        return problem(HttpStatus.CONFLICT, "step_not_started", "단계를 시작하지 못했습니다: " + exception.getMessage());
    }

    private ProblemDetail problem(HttpStatus status, String code, String message) {
        ProblemDetail detail = ProblemDetail.forStatusAndDetail(status, message);
        detail.setTitle("Build request rejected");
        detail.setProperty("code", code);
        return detail;
    }
}
