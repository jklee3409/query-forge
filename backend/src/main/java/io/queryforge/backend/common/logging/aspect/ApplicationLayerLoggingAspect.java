package io.queryforge.backend.common.logging.aspect;

import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.annotation.Pointcut;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Logs how long the calls between controllers and services take. Arguments and results are never logged, because they
 * hold questions, answers and API keys.
 */
@Aspect
@Component
@Slf4j
@Order(Ordered.HIGHEST_PRECEDENCE + 50)
public class ApplicationLayerLoggingAspect {

    /** Set while a logged call runs on this thread, so the calls inside it know that they are not the first one. */
    private static final ThreadLocal<Boolean> INSIDE_CALL = new ThreadLocal<>();

    @Pointcut("execution(public * io.queryforge.backend..*Controller.*(..))")
    public void anyControllerPublicMethod() {
    }

    // RuntimeEnvService only reads settings, and every request does that many times.
    @Pointcut("(execution(public * io.queryforge.backend..*Service.*(..))"
            + " && !execution(* io.queryforge.backend.rag.provider.environment.service.RuntimeEnvService.*(..)))"
            + " || execution(public * io.queryforge.backend.admin.pipeline.execution.service.*CommandRunner.*(..))"
            + " || execution(public * io.queryforge.backend.rag.retrieval.routing.service.QueryStrategyRouter.*(..))"
            + " || execution(public * io.queryforge.backend.rag.retrieval.agentic.fusion.service.SearchResultMerger.*(..))"
            + " || execution(public * io.queryforge.backend.rag.provider..*Gateway.*(..))")
    public void anyServicePublicMethod() {
    }

    @Around("anyControllerPublicMethod() || anyServicePublicMethod()")
    public Object logCall(ProceedingJoinPoint joinPoint) throws Throwable {
        String call = joinPoint.getSignature().getDeclaringType().getSimpleName() + "."
                + joinPoint.getSignature().getName();
        boolean outermost = INSIDE_CALL.get() == null;
        if (outermost) {
            INSIDE_CALL.set(true);
            log.info("{} started | {}", call, request());
        }
        long startedAt = System.nanoTime();
        try {
            Object result = joinPoint.proceed();
            log.info("{} finished in {} ms", call, elapsedMs(startedAt));
            return result;
        } catch (Throwable exception) {
            // The stack trace of the outermost call holds every cause, so the calls inside it only name the type.
            if (outermost) {
                log.error("{} failed after {} ms", call, elapsedMs(startedAt), exception);
            } else {
                log.info("{} failed after {} ms with {}", call, elapsedMs(startedAt), exception.getClass().getSimpleName());
            }
            throw exception;
        } finally {
            if (outermost) {
                INSIDE_CALL.remove();
            }
        }
    }

    /** Without the query string, which can hold search words. */
    private String request() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                ? attributes.getRequest().getMethod() + " " + attributes.getRequest().getRequestURI()
                : "no request";
    }

    private long elapsedMs(long startedAt) {
        return (System.nanoTime() - startedAt) / 1_000_000L;
    }
}
