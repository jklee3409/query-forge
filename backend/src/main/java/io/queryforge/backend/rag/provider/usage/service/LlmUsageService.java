package io.queryforge.backend.rag.provider.usage.service;

import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionRequest;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult.FailureType;
import io.queryforge.backend.rag.provider.environment.service.RuntimeEnvService;
import io.queryforge.backend.rag.provider.usage.exception.LlmCallBlockedException;
import io.queryforge.backend.rag.provider.usage.exception.LlmCallBlockedException.Reason;
import io.queryforge.backend.rag.provider.usage.model.LlmUsagePolicy;
import io.queryforge.backend.rag.provider.usage.model.LlmUsagePolicy.Price;
import io.queryforge.backend.rag.provider.usage.repository.LlmUsageRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.ZoneId;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/** Keeps the daily cost limit shared with the pipeline by reserving the highest possible cost before each call. */
@Slf4j
@Service
public class LlmUsageService {

    private static final String LIMIT_KEY = "QUERY_FORGE_LLM_DAILY_COST_LIMIT_USD";
    private static final int BYTES_PER_TOKEN = 3;
    private final LlmUsageRepository repository;
    private final RuntimeEnvService runtimeEnvService;
    private final TransactionTemplate transaction;

    public LlmUsageService(
            LlmUsageRepository repository,
            RuntimeEnvService runtimeEnvService,
            PlatformTransactionManager transactionManager
    ) {
        this.repository = repository;
        this.runtimeEnvService = runtimeEnvService;
        // The caller's transaction would keep the lock during the model call and drop the record on rollback.
        transaction = new TransactionTemplate(transactionManager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** For showing the limit before calls are made. Empty when no limit is configured; every call is blocked then. */
    public Optional<DailyBudget> findDailyBudget() {
        LlmUsagePolicy policy = policy();
        return policy == null || policy.dailyLimitUsd() == null ? Optional.empty() : Optional.of(new DailyBudget(
                policy.dailyLimitUsd(), repository.costToday(policy.timezone()), policy.timezone()));
    }

    public Optional<Price> findPrice(String model) {
        return Optional.ofNullable(policy()).flatMap(policy -> policy.price(model));
    }

    public Reservation reserve(ChatCompletionRequest request) {
        String purpose = request.stage().name().toLowerCase(Locale.ROOT);
        try {
            LlmUsagePolicy policy = policy();
            if (policy == null || policy.dailyLimitUsd() == null) {
                throw block(request, purpose, Reason.LIMIT_NOT_CONFIGURED,
                        "하루 LLM 비용 한도를 읽을 수 없어 모델을 부르지 않았습니다. " + LlmUsagePolicy.FILE + "의 "
                                + "daily_cost_limit_usd 또는 " + LIMIT_KEY + " 값을 확인하세요.");
            }
            Price price = policy.price(request.model()).orElse(null);
            if (price == null) {
                throw block(request, purpose, Reason.PRICE_NOT_CONFIGURED,
                        "모델 " + request.model() + "의 단가가 없어 부르지 않았습니다. "
                                + LlmUsagePolicy.FILE + "에 단가를 추가하세요.");
            }
            long inputTokens = estimateTokens(request.systemPrompt()) + estimateTokens(request.userPrompt())
                    + estimateTokens(request.responseSchema());
            BigDecimal cost = price.cost(inputTokens, request.maxOutputTokens());
            UUID usageId = transaction.execute(status -> {
                repository.lock();
                if (repository.costToday(policy.timezone()).add(cost).compareTo(policy.dailyLimitUsd()) > 0) {
                    return null;
                }
                return repository.insertReserved(
                        purpose, request.provider(), request.model(), inputTokens, request.maxOutputTokens(), cost);
            });
            if (usageId == null) {
                throw block(request, purpose, Reason.DAILY_LIMIT_REACHED,
                        "오늘의 LLM 비용 한도 $" + policy.dailyLimitUsd().toPlainString()
                                + "에 도달해 모델을 부르지 않았습니다. " + policy.timezone().getId()
                                + " 기준 자정이 지나면 다시 부를 수 있습니다.");
            }
            return new Reservation(usageId, price);
        } catch (DataAccessException | TransactionException exception) {
            throw new LlmCallBlockedException(Reason.USAGE_STORE_UNAVAILABLE,
                    "LLM 사용량을 기록할 수 없어 모델을 부르지 않았습니다.", exception);
        }
    }

    public void settle(Reservation reservation, ChatCompletionResult result) {
        String status = result.succeeded() ? "succeeded" : "failed";
        ChatCompletionResult.Usage usage = result.usage();
        boolean httpError = !result.succeeded() && result.failure().type() == FailureType.HTTP_STATUS;
        try {
            if (usage != null) {
                repository.settle(reservation.usageId(), status, null, usage.inputTokens(), usage.outputTokens(),
                        reservation.price().cost(usage.inputTokens(), usage.outputTokens()));
            } else if (httpError || result.httpCalls() == 0) {
                Integer httpStatus = httpError ? result.failure().statusCode() : null;
                repository.settle(reservation.usageId(), status, httpStatus, 0, 0, BigDecimal.ZERO);
            } else {
                // Without a reported usage, such as after a timeout, the call may have been billed.
                repository.settleWithEstimate(reservation.usageId(), status);
            }
        } catch (DataAccessException exception) {
            // The reserved row stays and counts with its highest possible cost.
            log.warn("Failed to record LLM usage. usageId={}, cause={}",
                    reservation.usageId(), exception.getClass().getSimpleName());
        }
    }

    private LlmCallBlockedException block(
            ChatCompletionRequest request, String purpose, Reason reason, String message
    ) {
        repository.insertBlocked(purpose, request.provider(), request.model(), reason.getCode());
        return new LlmCallBlockedException(reason, message, null);
    }

    private LlmUsagePolicy policy() {
        try {
            return LlmUsagePolicy.parse(
                    Files.readString(runtimeEnvService.projectFile(LlmUsagePolicy.FILE), StandardCharsets.UTF_8),
                    runtimeEnvService.get(LIMIT_KEY));
        } catch (IOException | RuntimeException exception) {
            log.warn("Failed to read the LLM usage policy: {}", exception.toString());
            return null;
        }
    }

    /** Higher than the real count for both English and Korean text. */
    private long estimateTokens(String text) {
        return text == null ? 0 : text.getBytes(StandardCharsets.UTF_8).length / BYTES_PER_TOKEN + 1;
    }

    public record DailyBudget(BigDecimal limitUsd, BigDecimal usedTodayUsd, ZoneId timezone) {
    }

    public record Reservation(UUID usageId, Price price) {
    }
}
