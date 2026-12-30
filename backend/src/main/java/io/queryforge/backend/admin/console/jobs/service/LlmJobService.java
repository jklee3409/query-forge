package io.queryforge.backend.admin.console.jobs.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.queryforge.backend.admin.console.evaluation.run.repository.RagTestRunRepository;
import io.queryforge.backend.admin.console.gating.repository.GatingRepository;
import io.queryforge.backend.admin.console.jobs.dto.LlmJobDtos;
import io.queryforge.backend.admin.console.jobs.model.ApprovedLlmJob;
import io.queryforge.backend.admin.console.jobs.model.LlmJobType;
import io.queryforge.backend.admin.console.jobs.repository.LlmJobRepository;
import io.queryforge.backend.admin.console.jobs.result.service.LlmJobResultService;
import io.queryforge.backend.admin.console.synthetic.repository.SyntheticGenerationRepository;
import io.queryforge.backend.rag.experiment.command.dto.ExperimentCommandDtos;
import io.queryforge.backend.rag.experiment.command.service.ExperimentPipelineService;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
@Slf4j
public class LlmJobService {

    private final LlmJobResultService resultService;
    private static final int MAX_CONCURRENT_WORKERS = 3;
    private static final int MAX_TOKENS_TRUNCATED_RETRY_LIMIT = 1;
    private static final int MALFORMED_RESPONSE_RETRY_LIMIT = 3;
    /** The model answered and was paid, but the answer could not be used. Written by llm_client.py. */
    private static final Set<String> MALFORMED_RESPONSE_CATEGORIES = Set.of(
            "invalid_json", "schema_mismatch", "missing_required_key", "response_empty", "response_blocked");
    /** Read by llm_usage.py before each call. */
    private static final String MAX_LLM_CALLS = "max_llm_calls";
    private static final String FAILURE_CATEGORY_MAX_TOKENS_TRUNCATED = "max_tokens_truncated";
    private static final String RETRIEVAL_CONTEXT_UNAVAILABLE = "retrieval_context_unavailable";
    private static final String RETRIEVAL_CONTEXT_MISMATCH = "retrieval_context_mismatch";
    private static final String FAILURE_POLICY_FAILED_NEEDS_CONFIG = "failed_needs_config";
    private static final String FAILURE_POLICY_NOT_RETRIED = "not_retried";

    /**
     * Written by the pipeline and LlmCallBlockedException. The next attempt would fail the same way until someone fixes
     * the key, the payment, the price or the limit, or until the quota of the provider is reset.
     */
    private static final Pattern NOT_RETRIED_CATEGORY_PATTERN = Pattern.compile(
            "\\b(llm_request_rejected|llm_provider_quota_reached|llm_daily_limit_reached|llm_daily_limit_not_configured|llm_price_not_configured"
                    + "|llm_job_call_limit_reached)\\b"
    );

    private static final Pattern FAILURE_CATEGORY_PATTERN = Pattern.compile(
            "(?:category|failure_category)\"?\\s*[:=]\\s*\"?([A-Za-z0-9_-]+)\"?",
            Pattern.CASE_INSENSITIVE
    );
    private final LlmJobRepository llmJobRepository;
    private final RagTestRunRepository ragTestRunRepository;
    private final GatingRepository gatingRepository;
    private final SyntheticGenerationRepository generationRepository;
    private final ExperimentPipelineService experimentPipelineService;
    private final ObjectMapper objectMapper;
    private final PlatformTransactionManager transactionManager;

    @Autowired
    @Qualifier("llmJobExecutor")
    private ExecutorService llmJobExecutor;

    private final ConcurrentLinkedDeque<UUID> queue = new ConcurrentLinkedDeque<>();

    private final Set<UUID> queuedIds = ConcurrentHashMap.newKeySet();

    private final AtomicInteger activeWorkers = new AtomicInteger(0);

    @PostConstruct
    void recoverQueuedJobs() {
        List<UUID> cancelledJobs = llmJobRepository.finalizeCancelRequestedJobs(200);
        for (UUID jobId : cancelledJobs) {
            llmJobRepository.markRemainingItemsCancelled(jobId);
            llmJobRepository.findJob(jobId).ifPresent(this::markRelatedCancelled);
        }
        if (!cancelledJobs.isEmpty()) {
            log.warn("Recovered {} cancel_requested LLM jobs to cancelled state after restart.", cancelledJobs.size());
        }

        List<UUID> recoveredJobs = llmJobRepository.recoverInterruptedJobs(200);
        for (UUID jobId : recoveredJobs) {
            llmJobRepository.resetRunningItemsToQueued(jobId);
        }
        if (!recoveredJobs.isEmpty()) {
            log.warn("Recovered {} interrupted LLM jobs to queued state after restart.", recoveredJobs.size());
        }

        List<UUID> queuedJobs = llmJobRepository.findQueuedJobIds(500);
        for (UUID jobId : queuedJobs) {
            enqueue(jobId);
        }
        if (!queuedJobs.isEmpty()) {
            log.info("Bootstrapped {} queued LLM jobs into in-memory queue.", queuedJobs.size());
        }
    }

    @Transactional(readOnly = true)
    public List<LlmJobDtos.LlmJobRow> listJobs(Integer limit) {
        return llmJobRepository.findJobs(limit);
    }

    @Transactional(readOnly = true)
    public LlmJobDtos.LlmJobRow getJob(UUID jobId) {
        return llmJobRepository.findJob(jobId)
                .orElseThrow(() -> new IllegalArgumentException("llm job not found: " + jobId));
    }

    @Transactional(readOnly = true)
    public List<LlmJobDtos.LlmJobItemRow> listJobItems(UUID jobId) {
        return llmJobRepository.findJobItems(jobId);
    }

    @Transactional
    public UUID createGenerationJob(UUID generationBatchId, String experimentName, String createdBy) {
        return createGenerationJob(generationBatchId, experimentName, createdBy, null);
    }

    /** @param approved null for a job started on the generation screen, which is retried without a limit */
    @Transactional
    public UUID createGenerationJob(
            UUID generationBatchId, String experimentName, String createdBy, ApprovedLlmJob approved
    ) {
        JsonNode commandArgs = commandArgs(experimentName, "generate-queries", approved);
        int maxRetries = approved == null ? -1 : approved.maxRetries();
        UUID jobId = llmJobRepository.createJob(
                LlmJobType.GENERATE_SYNTHETIC_QUERY.name(),
                "generate-queries",
                experimentName,
                commandArgs,
                generationBatchId,
                null,
                null,
                1,
                maxRetries,
                createdBy
        );
        llmJobRepository.createJobItem(jobId, 1, "generate-queries", commandArgs, maxRetries);
        enqueue(jobId);
        return jobId;
    }

    private JsonNode commandArgs(String experimentName, String command, ApprovedLlmJob approved) {
        ObjectNode args = objectMapper.createObjectNode().put("experiment", experimentName).put("command", command);
        return approved == null ? args : args.put(MAX_LLM_CALLS, approved.maxLlmCalls());
    }

    @Transactional
    public UUID createGatingJob(UUID gatingBatchId, String experimentName, String createdBy) {
        return createGatingJob(gatingBatchId, experimentName, createdBy, null);
    }

    @Transactional
    public UUID createGatingJob(
            UUID gatingBatchId, String experimentName, String createdBy, ApprovedLlmJob approved
    ) {
        JsonNode commandArgs = commandArgs(experimentName, "gate-queries", approved);
        int maxRetries = approved == null ? 5 : approved.maxRetries();
        UUID jobId = llmJobRepository.createJob(
                LlmJobType.RUN_LLM_SELF_EVAL.name(),
                "gate-queries",
                experimentName,
                commandArgs,
                null,
                gatingBatchId,
                null,
                1,
                maxRetries,
                createdBy
        );
        llmJobRepository.createJobItem(jobId, 1, "gate-queries", commandArgs, maxRetries);
        enqueue(jobId);
        return jobId;
    }

    /** Runs only the first step of a RAG test and calls no LLM. A job type of its own would need a new CHECK constraint. */
    @Transactional
    public UUID createMemoryBuildJob(String experimentName, String createdBy) {
        JsonNode commandArgs = commandArgs(experimentName, "build-memory", null);
        UUID jobId = llmJobRepository.createJob(
                LlmJobType.RUN_RAG_TEST.name(),
                "build-memory",
                experimentName,
                commandArgs,
                null,
                null,
                null,
                1,
                1,
                createdBy
        );
        llmJobRepository.createJobItem(jobId, 1, "build-memory", commandArgs, 1);
        enqueue(jobId);
        return jobId;
    }

    @Transactional
    public UUID createChunkEmbeddingMaterializationJob(String experimentName, String createdBy) {
        JsonNode commandArgs = objectMapper.valueToTree(
                Map.of("experiment", experimentName, "command", "materialize-chunk-embeddings")
        );
        UUID jobId = llmJobRepository.createJob(
                LlmJobType.MATERIALIZE_CHUNK_EMBEDDINGS.name(),
                "materialize-chunk-embeddings",
                experimentName,
                commandArgs,
                null,
                null,
                null,
                1,
                1,
                createdBy
        );
        llmJobRepository.createJobItem(jobId, 1, "materialize-chunk-embeddings", commandArgs, 1);
        enqueue(jobId);
        return jobId;
    }

    @Transactional
    public UUID createRagTestJob(UUID ragTestRunId, String experimentName, String createdBy) {
        JsonNode commandArgs = objectMapper.valueToTree(Map.of("experiment", experimentName));
        UUID jobId = llmJobRepository.createJob(
                LlmJobType.RUN_RAG_TEST.name(),
                "rag-pipeline",
                experimentName,
                commandArgs,
                null,
                null,
                ragTestRunId,
                3,
                1,
                createdBy
        );
        llmJobRepository.createJobItem(
                jobId,
                1,
                "build-memory",
                objectMapper.valueToTree(Map.of("experiment", experimentName, "command", "build-memory")),
                1
        );
        llmJobRepository.createJobItem(
                jobId,
                2,
                "eval-retrieval",
                objectMapper.valueToTree(Map.of("experiment", experimentName, "command", "eval-retrieval")),
                1
        );
        llmJobRepository.createJobItem(
                jobId,
                3,
                "eval-answer",
                objectMapper.valueToTree(Map.of("experiment", experimentName, "command", "eval-answer")),
                1
        );
        enqueue(jobId);
        return jobId;
    }

    @Transactional
    public void pauseJob(UUID jobId) {
        llmJobRepository.requestPause(jobId);
    }

    @Transactional
    public void resumeJob(UUID jobId) {
        llmJobRepository.resumePaused(jobId);
        enqueue(jobId);
    }

    @Transactional
    public void cancelJob(UUID jobId) {
        llmJobRepository.requestCancel(jobId);
        experimentPipelineService.cancelRunningCommand(jobId.toString());
        llmJobRepository.findJob(jobId).ifPresent(job -> {
            if ("cancelled".equalsIgnoreCase(job.jobStatus())) {
                llmJobRepository.markRemainingItemsCancelled(jobId);
                markRelatedCancelled(job);
                queuedIds.remove(jobId);
                queue.remove(jobId);
            }
        });
    }

    @Transactional
    public void retryJob(UUID jobId) {
        if (llmJobRepository.retryFailed(jobId)) {
            llmJobRepository.prepareItemsForRetry(jobId);
            enqueue(jobId);
        }
    }

    private void enqueue(UUID jobId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    enqueueNow(jobId);
                }
            });
            return;
        }
        enqueueNow(jobId);
    }

    private void enqueueNow(UUID jobId) {
        if (!queuedIds.add(jobId)) {
            return;
        }
        queue.offer(jobId);
        runWorkersIfNeeded();
    }

    private void runWorkersIfNeeded() {
        while (true) {
            if (queue.isEmpty()) {
                return;
            }
            int current = activeWorkers.get();
            if (current >= MAX_CONCURRENT_WORKERS) {
                return;
            }
            if (activeWorkers.compareAndSet(current, current + 1)) {
                try {
                    llmJobExecutor.execute(this::workerLoop);
                } catch (RuntimeException exception) {
                    activeWorkers.decrementAndGet();
                    throw exception;
                }
                return;
            }
        }
    }

    private void workerLoop() {
        try {
            while (true) {
                UUID jobId = queue.poll();
                if (jobId == null) {
                    break;
                }
                queuedIds.remove(jobId);
                Optional<LlmJobDtos.LlmJobRow> jobOptional = llmJobRepository.findJob(jobId);
                if (jobOptional.isEmpty()) {
                    continue;
                }
                LlmJobDtos.LlmJobRow job = jobOptional.get();
                if (!"queued".equalsIgnoreCase(job.jobStatus())) {
                    continue;
                }
                if (job.nextRunAt() != null && job.nextRunAt().isAfter(Instant.now())) {
                    long delaySeconds = Math.max(1L, job.nextRunAt().getEpochSecond() - Instant.now().getEpochSecond());
                    scheduleEnqueue(job.jobId(), delaySeconds);
                    continue;
                }
                executeJob(jobId, job.nextRunAt());
            }
        } finally {
            activeWorkers.decrementAndGet();
            if (!queue.isEmpty()) {
                runWorkersIfNeeded();
            }
        }
    }

    private void executeJob(UUID jobId, Instant expectedNextRunAt) {
        if (!llmJobRepository.tryMarkJobRunning(jobId, expectedNextRunAt)) {
            return;
        }
        LlmJobDtos.LlmJobRow job = llmJobRepository.findJob(jobId)
                .orElseThrow(() -> new IllegalStateException("llm job missing after claim: " + jobId));
        if (job.generationBatchId() != null) {
            generationRepository.markGenerationBatchRunning(job.generationBatchId());
        }
        if (job.gatingBatchId() != null) {
            gatingRepository.markGatingBatchRunning(job.gatingBatchId());
        }
        if (job.ragTestRunId() != null) {
            ragTestRunRepository.markRagTestRunRunning(job.ragTestRunId());
        }

        List<LlmJobDtos.LlmJobItemRow> items = llmJobRepository.findJobItems(job.jobId());
        int totalItems = Math.max(1, items.size());
        int processed = 0;
        Map<String, JsonNode> resultByCommand = new LinkedHashMap<>();
        for (LlmJobDtos.LlmJobItemRow item : items) {
            String command = item.payloadJson().path("command").asText(item.itemType());
            if ("completed".equalsIgnoreCase(item.itemStatus())) {
                resultByCommand.putIfAbsent(command, item.resultJson());
                processed += 1;
            }
        }
        if (processed > 0) {
            llmJobRepository.markJobProgress(
                    job.jobId(),
                    processed,
                    totalItems,
                    (processed * 100.0) / totalItems,
                    objectMapper.valueToTree(Map.of("resume_from_completed_items", processed))
            );
        }

        boolean finalizing = false;
        String retrievalContextFailure = "";
        String finalStatus;
        try {
            for (LlmJobDtos.LlmJobItemRow item : items) {
                String command = item.payloadJson().path("command").asText(item.itemType());
                String experiment = item.payloadJson().path("experiment").asText(job.experimentName());
                if ("completed".equalsIgnoreCase(item.itemStatus())) {
                    continue;
                }
                LlmJobDtos.LlmJobRow current = llmJobRepository.findJob(job.jobId())
                        .orElseThrow(() -> new IllegalStateException("llm job missing while running: " + job.jobId()));
                if (finishStopRequest(current, current.jobStatus())) {
                    return;
                }
                llmJobRepository.markItemRunning(item.jobItemId());
                ExperimentCommandDtos.ExperimentCommandRequest request =
                        new ExperimentCommandDtos.ExperimentCommandRequest(command, experiment);
                String executionKey = job.jobId().toString();
                JsonNode retrievalResult = resultByCommand.get("eval-retrieval");
                UUID retrievalRunId = retrievalRunIdForAnswer(command, retrievalResult);
                ExperimentCommandDtos.ExperimentCommandResponse response = retrievalRunId == null
                        ? experimentPipelineService.run(request, executionKey)
                        : experimentPipelineService.run(request, executionKey, retrievalRunId);
                resultByCommand.put(command, response.summary());
                LlmJobDtos.LlmJobRow afterRun = llmJobRepository.findJob(job.jobId())
                        .orElseThrow(() -> new IllegalStateException("llm job missing after command run: " + job.jobId()));
                if ("cancel_requested".equalsIgnoreCase(afterRun.jobStatus())) {
                    JsonNode cancellationSnapshot = buildCommandObservation(
                            job,
                            item,
                            command,
                            experiment,
                            response,
                            "cancel_requested_during_command",
                            trimError(response.stderr(), response.stdout())
                    );
                    if (isSyntheticGenerationJob(job)) {
                        llmJobRepository.preserveFailureSnapshot(job.jobId(), item.jobItemId(), cancellationSnapshot);
                    }
                    llmJobRepository.markRemainingItemsCancelled(job.jobId());
                    llmJobRepository.markCancelled(
                            job.jobId(),
                            objectMapper.valueToTree(Map.of("reason", "cancel_requested_during_command", "last_command", command))
                    );
                    markRelatedCancelled(afterRun);
                    return;
                }
                if (response.exitCode() != 0) {
                    String errorMessage = trimError(response.stderr(), response.stdout());
                    if (LlmJobType.RUN_RAG_TEST.name().equals(job.jobType()) && "eval-answer".equals(command)) {
                        RetrievalContextFailure contextFailure = readRetrievalContextFailure(
                                response.summary(), retrievalRunId == null ? null : retrievalResult, errorMessage);
                        if (contextFailure != null) {
                            retrievalContextFailure = contextFailure.category();
                            errorMessage = contextFailure.message();
                        }
                    }
                    ObjectNode failureSnapshot = buildCommandObservation(
                            job,
                            item,
                            command,
                            experiment,
                            response,
                            "command_failed",
                            errorMessage
                    );
                    if (!retrievalContextFailure.isBlank()) {
                        failureSnapshot.put("failure_category", retrievalContextFailure);
                    }
                    resultByCommand.put(command, failureSnapshot);
                    llmJobRepository.markItemFailed(
                            item.jobItemId(),
                            errorMessage,
                            failureSnapshot
                    );
                    throw new IllegalStateException(command + " failed: " + errorMessage);
                }
                llmJobRepository.markItemCompleted(item.jobItemId(), response.summary());
                processed += 1;
                llmJobRepository.markJobProgress(
                        job.jobId(),
                        processed,
                        totalItems,
                        (processed * 100.0) / totalItems,
                        objectMapper.valueToTree(Map.of("last_command", command))
                );
            }

            finalizing = true;
            finalStatus = resultService.finalizeJob(job, resultByCommand);
        } catch (RuntimeException exception) {
            handleJobFailure(job, resultByCommand, exception, finalizing, retrievalContextFailure);
            return;
        }
        finishStopRequest(job, finalStatus);
    }

    private boolean finishStopRequest(LlmJobDtos.LlmJobRow job, String status) {
        if ("pause_requested".equals(status)) {
            llmJobRepository.markRemainingItemsCancelled(job.jobId());
            llmJobRepository.markPaused(job.jobId(), objectMapper.valueToTree(Map.of("reason", status)));
            return true;
        }
        if ("cancel_requested".equals(status)) {
            llmJobRepository.markRemainingItemsCancelled(job.jobId());
            llmJobRepository.markCancelled(job.jobId(), objectMapper.valueToTree(Map.of("reason", status)));
            markRelatedCancelled(job);
            return true;
        }
        return false;
    }

    /** Answers are scored on the search results of the finished run whenever that run saved them. */
    private UUID retrievalRunIdForAnswer(String command, JsonNode retrievalResult) {
        if (!"eval-answer".equals(command) || retrievalResult == null
                || (retrievalResult.path("eval_policy_version").asInt() != 2
                && !retrievalResult.hasNonNull("java_retrieval_context_path"))) {
            return null;
        }
        return UUID.fromString(retrievalResult.path("experiment_run_id").asText());
    }

    private RetrievalContextFailure readRetrievalContextFailure(
            JsonNode summary, JsonNode retrievalResult, String fallbackMessage
    ) {
        if (summary == null) {
            return null;
        }
        String category = summary.path("failure_category").asText();
        String message = summary.path("error").asText(fallbackMessage);
        if (RETRIEVAL_CONTEXT_MISMATCH.equals(category)) {
            return new RetrievalContextFailure(category, message);
        }
        if (!RETRIEVAL_CONTEXT_UNAVAILABLE.equals(category) || retrievalResult == null) {
            return null;
        }
        String expectedHash = retrievalResult.path("config_hash").asText();
        if (expectedHash.isBlank() || !expectedHash.equals(summary.path("recovery_config_hash").asText())) {
            return new RetrievalContextFailure(RETRIEVAL_CONTEXT_MISMATCH,
                    message + " Recovery requires the original retrieval configuration (config_hash mismatch).");
        }
        return new RetrievalContextFailure(category, message);
    }

    private void handleJobFailure(
            LlmJobDtos.LlmJobRow job,
            Map<String, JsonNode> resultByCommand,
            RuntimeException exception,
            boolean finalizing,
            String retrievalContextFailure
    ) {
        Long retryDelaySeconds;
        if (finalizing || LlmJobType.RUN_RAG_TEST.name().equals(job.jobType())) {
            JobFailure failure = new TransactionTemplate(transactionManager).execute(transaction -> {
                String status = llmJobRepository.lockJobStatus(job.jobId()).orElse(null);
                Long delay = "running".equals(status)
                        ? recordJobFailure(job, resultByCommand, exception, finalizing, retrievalContextFailure)
                        : null;
                return new JobFailure(status, delay);
            });
            finishStopRequest(job, failure.jobStatus());
            retryDelaySeconds = failure.retryDelaySeconds();
        } else {
            retryDelaySeconds = recordJobFailure(job, resultByCommand, exception, false, "");
        }
        if (retryDelaySeconds != null) {
            scheduleEnqueue(job.jobId(), retryDelaySeconds);
        }
    }

    private Long recordJobFailure(
            LlmJobDtos.LlmJobRow job,
            Map<String, JsonNode> resultByCommand,
            RuntimeException exception,
            boolean finalizing,
            String retrievalContextFailure
    ) {
        int nextRetry = (job.retryCount() == null ? 0 : job.retryCount()) + 1;
        int maxRetries = job.maxRetries() == null ? 0 : job.maxRetries();
        String errorMessage = exception.getMessage() == null ? "job_failed" : exception.getMessage();
        if (RETRIEVAL_CONTEXT_UNAVAILABLE.equals(retrievalContextFailure)) {
            UUID runId = retrievalRunIdForAnswer("eval-answer", resultByCommand.get("eval-retrieval"));
            if (!llmJobRepository.reopenCompletedRetrieval(job.jobId(), runId, errorMessage)) {
                retrievalContextFailure = RETRIEVAL_CONTEXT_MISMATCH;
                errorMessage += " The completed retrieval step could not be reopened.";
            }
        }
        String failureCategory = retrievalContextFailure.isBlank()
                ? resolveFailureCategory(errorMessage, resultByCommand) : retrievalContextFailure;
        String failurePolicy = failurePolicyForCategory(failureCategory);
        if (isSyntheticGenerationJob(job)) {
            llmJobRepository.preserveFailureSnapshot(
                    job.jobId(),
                    null,
                    buildJobFailureAttempt(job, resultByCommand, errorMessage, nextRetry, failureCategory, failurePolicy)
            );
        }
        if (!RETRIEVAL_CONTEXT_MISMATCH.equals(retrievalContextFailure)
                && shouldRetryFailure(job, nextRetry, maxRetries, failureCategory)) {
            long backoffSeconds = (long) Math.min(60, Math.pow(2, nextRetry) * 2);
            Instant nextRunAt = Instant.now().plusSeconds(backoffSeconds);
            llmJobRepository.prepareItemsForRetry(job.jobId());
            llmJobRepository.queueJobWithBackoff(job.jobId(), nextRetry, nextRunAt, errorMessage);
            return backoffSeconds;
        }

        Integer purgedSyntheticQueries = null;
        String cleanupError = null;
        // Finalization retries reuse the raw queries written by the completed Python command. After a rejected, blocked or
        // malformed call the queries that were already paid for stay, and a manual retry continues after them.
        if (job.generationBatchId() != null && !finalizing && !isApproved(job)
                && !isNotRetried(failureCategory) && !isMalformedResponse(failureCategory)) {
            try {
                purgedSyntheticQueries = generationRepository.deleteSyntheticQueriesByGenerationBatch(job.generationBatchId());
            } catch (RuntimeException cleanupException) {
                cleanupError = cleanupException.getMessage();
                log.error(
                        "Failed to purge synthetic queries for failed generation batch. batchId={}, jobId={}",
                        job.generationBatchId(),
                        job.jobId(),
                        cleanupException
                );
            }
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("error", errorMessage);
        payload.put("steps", resultByCommand);
        if (!failureCategory.isBlank()) {
            payload.put("failure_category", failureCategory);
        }
        if (!failurePolicy.isBlank()) {
            payload.put("failure_policy", failurePolicy);
            payload.put(
                    "retry_policy",
                    Map.of(
                            "category", failureCategory,
                            "max_retries_for_category",
                            isNotRetried(failureCategory) ? 0 : MAX_TOKENS_TRUNCATED_RETRY_LIMIT,
                            "retry_exhausted", true
                    )
            );
        }
        if (purgedSyntheticQueries != null || cleanupError != null) {
            Map<String, Object> cleanupPayload = new LinkedHashMap<>();
            if (purgedSyntheticQueries != null) {
                cleanupPayload.put("purged_synthetic_queries", purgedSyntheticQueries);
            }
            if (cleanupError != null && !cleanupError.isBlank()) {
                cleanupPayload.put("cleanup_error", cleanupError);
            }
            payload.put("cleanup", cleanupPayload);
        }
        JsonNode resultJson = objectMapper.valueToTree(payload);
        llmJobRepository.markJobFailed(job.jobId(), errorMessage, resultJson);
        if (job.generationBatchId() != null) {
            generationRepository.failGenerationBatch(job.generationBatchId(), errorMessage, resultJson);
        }
        if (job.gatingBatchId() != null) {
            gatingRepository.failGatingBatch(job.gatingBatchId(), errorMessage);
        }
        if (job.ragTestRunId() != null) {
            ragTestRunRepository.failRagTestRun(job.ragTestRunId(), errorMessage);
        }
        return null;
    }

    private record JobFailure(String jobStatus, Long retryDelaySeconds) {
    }

    private record RetrievalContextFailure(String category, String message) {
    }

    private void markRelatedCancelled(LlmJobDtos.LlmJobRow job) {
        if (job.generationBatchId() != null) {
            try {
                int purged = isApproved(job)
                        ? 0 : generationRepository.deleteSyntheticQueriesByGenerationBatch(job.generationBatchId());
                if (purged > 0) {
                    log.info(
                            "Purged {} synthetic queries after generation job cancellation. batchId={}, jobId={}",
                            purged,
                            job.generationBatchId(),
                            job.jobId()
                    );
                }
            } catch (RuntimeException cleanupException) {
                log.warn(
                        "Failed to purge synthetic queries after generation job cancellation. batchId={}, jobId={}",
                        job.generationBatchId(),
                        job.jobId(),
                        cleanupException
                );
            }
            generationRepository.cancelGenerationBatch(job.generationBatchId(), "cancel requested by user");
        }
        if (job.gatingBatchId() != null) {
            gatingRepository.cancelGatingBatch(job.gatingBatchId(), "cancel requested by user");
        }
        if (job.ragTestRunId() != null) {
            ragTestRunRepository.cancelRagTestRun(job.ragTestRunId(), "cancel requested by user");
        }
    }

    private void scheduleEnqueue(UUID jobId, long delaySeconds) {
        long safeDelaySeconds = Math.max(1L, delaySeconds);
        CompletableFuture.runAsync(
                () -> enqueue(jobId),
                CompletableFuture.delayedExecutor(safeDelaySeconds, TimeUnit.SECONDS)
        );
    }

    private boolean isSyntheticGenerationJob(LlmJobDtos.LlmJobRow job) {
        return job != null && LlmJobType.GENERATE_SYNTHETIC_QUERY.name().equals(job.jobType());
    }

    private ObjectNode buildCommandObservation(
            LlmJobDtos.LlmJobRow job,
            LlmJobDtos.LlmJobItemRow item,
            String command,
            String experiment,
            ExperimentCommandDtos.ExperimentCommandResponse response,
            String reason,
            String errorMessage
    ) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("reason", reason);
        payload.put("job_type", job.jobType());
        payload.put("job_id", job.jobId().toString());
        if (job.generationBatchId() != null) {
            payload.put("generation_batch_id", job.generationBatchId().toString());
        }
        payload.put("command", command);
        payload.put("experiment", experiment);
        payload.put("job_retry_count", job.retryCount() == null ? 0 : job.retryCount());
        payload.put("item_order", item.itemOrder() == null ? 0 : item.itemOrder());
        payload.put("item_retry_count", item.retryCount() == null ? 0 : item.retryCount());
        payload.put("exit_code", response.exitCode());
        payload.put("error", firstNonBlank(errorMessage, response.stderr(), response.stdout()));
        String failureCategory = firstNonBlank(
                extractFailureCategory(errorMessage),
                extractFailureCategory(response.stderr()),
                extractFailureCategory(response.stdout()),
                extractFailureCategory(response.summary())
        );
        payload.put("failure_category", failureCategory);
        String failurePolicy = failurePolicyForCategory(failureCategory);
        if (!failurePolicy.isBlank()) {
            payload.put("failure_policy", failurePolicy);
        }
        payload.set("summary", nullableJson(response.summary()));
        payload.put("stderr", response.stderr() == null ? "" : response.stderr());
        payload.put("stdout", response.stdout() == null ? "" : response.stdout());
        payload.put("observed_at", Instant.now().toString());
        return payload;
    }

    private JsonNode buildJobFailureAttempt(
            LlmJobDtos.LlmJobRow job,
            Map<String, JsonNode> resultByCommand,
            String errorMessage,
            int nextRetry,
            String failureCategory,
            String failurePolicy
    ) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("reason", "job_retry_or_failure");
        payload.put("job_type", job.jobType());
        payload.put("job_id", job.jobId().toString());
        if (job.generationBatchId() != null) {
            payload.put("generation_batch_id", job.generationBatchId().toString());
        }
        payload.put("experiment", job.experimentName());
        payload.put("command", job.commandName());
        payload.put("retry_count_before_failure", job.retryCount() == null ? 0 : job.retryCount());
        payload.put("next_retry_count", nextRetry);
        payload.put("error", errorMessage);
        payload.put("failure_category", failureCategory == null ? "" : failureCategory);
        if (failurePolicy != null && !failurePolicy.isBlank()) {
            payload.put("failure_policy", failurePolicy);
        }
        payload.set("steps", objectMapper.valueToTree(resultByCommand));
        payload.put("observed_at", Instant.now().toString());
        return payload;
    }

    private boolean shouldRetryFailure(
            LlmJobDtos.LlmJobRow job,
            int nextRetry,
            int maxRetries,
            String failureCategory
    ) {
        if (isNotRetried(failureCategory)) {
            return false;
        }
        if (isMaxTokensTruncated(failureCategory)) {
            return nextRetry <= MAX_TOKENS_TRUNCATED_RETRY_LIMIT;
        }
        if (isMalformedResponse(failureCategory) && nextRetry > MALFORMED_RESPONSE_RETRY_LIMIT) {
            return false;
        }
        boolean unlimitedRetry = LlmJobType.GENERATE_SYNTHETIC_QUERY.name().equals(job.jobType()) && maxRetries < 0;
        return unlimitedRetry || nextRetry <= maxRetries;
    }

    private String resolveFailureCategory(String errorMessage, Map<String, JsonNode> resultByCommand) {
        return firstNonBlank(
                extractFailureCategory(errorMessage),
                extractFailureCategory(objectMapper.valueToTree(resultByCommand))
        );
    }

    private String failurePolicyForCategory(String failureCategory) {
        if (isNotRetried(failureCategory)) {
            return FAILURE_POLICY_NOT_RETRIED;
        }
        return isMaxTokensTruncated(failureCategory) ? FAILURE_POLICY_FAILED_NEEDS_CONFIG : "";
    }

    private boolean isNotRetried(String failureCategory) {
        return failureCategory != null && NOT_RETRIED_CATEGORY_PATTERN.matcher(failureCategory).matches();
    }

    private boolean isMalformedResponse(String failureCategory) {
        return failureCategory != null && MALFORMED_RESPONSE_CATEGORIES.contains(failureCategory);
    }

    private boolean isApproved(LlmJobDtos.LlmJobRow job) {
        return job.commandArgs() != null && job.commandArgs().has(MAX_LLM_CALLS);
    }

    private boolean isMaxTokensTruncated(String failureCategory) {
        return FAILURE_CATEGORY_MAX_TOKENS_TRUNCATED.equalsIgnoreCase(failureCategory == null ? "" : failureCategory);
    }

    private String extractFailureCategory(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        // Errors of earlier attempts can come first in the output, so the one that ended the run is looked up by name.
        Matcher notRetried = NOT_RETRIED_CATEGORY_PATTERN.matcher(value);
        if (notRetried.find()) {
            return notRetried.group(1);
        }
        Matcher matcher = FAILURE_CATEGORY_PATTERN.matcher(value);
        if (matcher.find()) {
            return matcher.group(1);
        }
        return "";
    }

    private String extractFailureCategory(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return "";
        }
        String direct = firstNonBlank(
                node.path("failure_category").asText(""),
                node.path("category").asText(""),
                node.path("error_category").asText("")
        );
        if (!direct.isBlank()) {
            return direct;
        }
        return extractFailureCategory(node.toString());
    }

    private JsonNode nullableJson(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return objectMapper.createArrayNode();
        }
        return node;
    }

    private String firstNonBlank(String... values) {
        if (values == null || values.length == 0) {
            return "";
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return "";
    }

    private String trimError(String stderr, String stdout) {
        String target = stderr != null && !stderr.isBlank() ? stderr : stdout;
        if (target == null) {
            return "";
        }
        String normalized = target.trim();
        if (normalized.length() <= 2000) {
            return normalized;
        }
        return normalized.substring(normalized.length() - 2000);
    }
}
