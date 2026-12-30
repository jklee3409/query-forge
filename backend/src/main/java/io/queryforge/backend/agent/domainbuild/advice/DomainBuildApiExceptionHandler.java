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
        ProblemDetail detail = ProblemDetail.forStatusAndDetail(status, exception.getMessage());
        detail.setTitle("Build request rejected");
        detail.setProperty("code", exception.code().value());
        return detail;
    }
}
