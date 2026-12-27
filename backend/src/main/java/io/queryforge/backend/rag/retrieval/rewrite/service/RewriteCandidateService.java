package io.queryforge.backend.rag.retrieval.rewrite.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionRequest;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult;
import io.queryforge.backend.rag.provider.chat.gateway.HttpChatClient;
import io.queryforge.backend.rag.provider.environment.model.ChatModelSettings;
import io.queryforge.backend.rag.provider.environment.model.ChatModelSettings.Stage;
import io.queryforge.backend.rag.provider.environment.model.RewriteModelSelection;
import io.queryforge.backend.rag.provider.environment.service.RuntimeEnvService;
import io.queryforge.backend.rag.provider.springai.gateway.SpringAiChatGateway;
import io.queryforge.backend.rag.retrieval.memory.model.MemoryCandidate;
import io.queryforge.backend.rag.retrieval.rewrite.dto.RewriteDtos;
import io.queryforge.backend.rag.retrieval.rewrite.dto.RewriteDtos.CandidateTemplate;
import io.queryforge.backend.rag.retrieval.rewrite.prompt.RewritePrompt;
import io.queryforge.backend.rag.retrieval.rewrite.prompt.RewritePrompt.PromptAsset;
import io.queryforge.backend.rag.retrieval.rewrite.prompt.RewriteResponseParser;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

@Component
public class RewriteCandidateService {

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(45);
    private final RuntimeEnvService runtimeEnvService;
    private final SpringAiChatGateway springAiChatGateway;
    private final HttpChatClient httpChatClient;
    private final RewritePrompt prompt;
    private final RewriteResponseParser responseParser;

    @Autowired
    public RewriteCandidateService(
            ObjectMapper objectMapper,
            RuntimeEnvService runtimeEnvService,
            SpringAiChatGateway springAiChatGateway
    ) {
        this.runtimeEnvService = runtimeEnvService;
        this.springAiChatGateway = springAiChatGateway;
        this.httpChatClient = new HttpChatClient(objectMapper);
        this.prompt = new RewritePrompt(objectMapper, runtimeEnvService);
        this.responseParser = new RewriteResponseParser(objectMapper);
    }

    public RewriteCandidateService(ObjectMapper objectMapper, RuntimeEnvService runtimeEnvService) {
        this(objectMapper, runtimeEnvService, null);
    }

    public List<CandidateTemplate> buildCandidates(
            String rawQuery,
            JsonNode sessionContext,
            List<MemoryCandidate> memories,
            int candidateCount,
            String rewriteQueryProfile,
            boolean anchorInjectionEnabled,
            JsonNode domainContext
    ) {
        return buildCandidates(rawQuery, sessionContext, memories, candidateCount, rewriteQueryProfile,
                anchorInjectionEnabled, domainContext, null);
    }

    public List<CandidateTemplate> buildCandidates(
            String rawQuery, JsonNode sessionContext, List<MemoryCandidate> memories, int candidateCount,
            String rewriteQueryProfile, boolean anchorInjectionEnabled, JsonNode domainContext,
            RewriteModelSelection modelSelection
    ) {
        return buildCandidates(rawQuery, sessionContext, memories, candidateCount, rewriteQueryProfile,
                anchorInjectionEnabled, domainContext, modelSelection, null);
    }

    public RewriteDtos.CandidateGeneration buildObservedCandidates(
            String rawQuery,
            JsonNode sessionContext,
            List<MemoryCandidate> memories,
            int candidateCount,
            String rewriteQueryProfile,
            boolean anchorInjectionEnabled,
            JsonNode domainContext
    ) {
        return buildObservedCandidates(rawQuery, sessionContext, memories, candidateCount, rewriteQueryProfile,
                anchorInjectionEnabled, domainContext, null);
    }

    public RewriteDtos.CandidateGeneration buildObservedCandidates(
            String rawQuery, JsonNode sessionContext, List<MemoryCandidate> memories, int candidateCount,
            String rewriteQueryProfile, boolean anchorInjectionEnabled, JsonNode domainContext,
            RewriteModelSelection modelSelection
    ) {
        long started = System.nanoTime();
        Observation observation = new Observation();
        List<CandidateTemplate> candidates = buildCandidates(rawQuery, sessionContext, memories, candidateCount,
                rewriteQueryProfile, anchorInjectionEnabled, domainContext, modelSelection, observation);
        return new RewriteDtos.CandidateGeneration(candidates, new RewriteDtos.GenerationDiagnostics(
                observation.attemptCount > 0, observation.succeeded, !observation.succeeded && !candidates.isEmpty(),
                observation.attemptCount, observation.promptAssetId, observation.provider, observation.model,
                observation.succeeded ? null : observation.failureReason, (System.nanoTime() - started) / 1_000_000L
        ), observation.promptMemories);
    }

    private List<CandidateTemplate> buildCandidates(
            String rawQuery,
            JsonNode sessionContext,
            List<MemoryCandidate> memories,
            int candidateCount,
            String rewriteQueryProfile,
            boolean anchorInjectionEnabled,
            JsonNode domainContext,
            RewriteModelSelection modelSelection,
            Observation observation
    ) {
        int limitedCount = Math.max(1, Math.min(candidateCount, 2));
        List<CandidateTemplate> fallback = heuristicCandidates(rawQuery, sessionContext, memories, limitedCount);
        Optional<PromptAsset> promptAsset = prompt.resolveAsset(rewriteQueryProfile);
        if (promptAsset.isEmpty()) {
            if (observation != null) observation.failureReason = "prompt_unavailable";
            return fallback;
        }
        if (observation != null) observation.promptAssetId = promptAsset.get().id();
        Optional<List<CandidateTemplate>> llmCandidates = requestLlmCandidates(
                promptAsset.get(), rawQuery, sessionContext, memories, limitedCount,
                rewriteQueryProfile, anchorInjectionEnabled, domainContext, modelSelection, observation
        );
        if (observation != null) observation.succeeded = llmCandidates.isPresent();
        return llmCandidates.orElse(fallback);
    }

    private static final class Observation {
        private int attemptCount;
        private boolean succeeded;
        private String promptAssetId;
        private String provider;
        private String model;
        private String failureReason = "provider_unavailable";
        private JsonNode promptMemories;

        void attempted(String provider, String model, int httpCalls) {
            attemptCount += httpCalls;
            this.provider = provider;
            this.model = model;
            failureReason = "provider_response_unusable";
        }
    }

    private Optional<List<CandidateTemplate>> requestLlmCandidates(
            PromptAsset promptAsset,
            String rawQuery,
            JsonNode sessionContext,
            List<MemoryCandidate> memories,
            int candidateCount,
            String rewriteQueryProfile,
            boolean anchorInjectionEnabled,
            JsonNode domainContext,
            RewriteModelSelection modelSelection,
            Observation observation
    ) {
        String provider = modelSelection == null ? ChatModelSettings.provider(runtimeEnvService) : modelSelection.provider();
        if (modelSelection == null) {
            Optional<List<CandidateTemplate>> springAiCandidates = requestSpringAiCandidates(
                    provider, promptAsset, rawQuery, sessionContext, memories, candidateCount, rewriteQueryProfile,
                    anchorInjectionEnabled, domainContext, observation
            );
            if (springAiCandidates.isPresent()) {
                return springAiCandidates;
            }
        }
        return requestDirectCandidates(
                provider,
                promptAsset,
                rawQuery,
                sessionContext,
                memories,
                candidateCount,
                rewriteQueryProfile,
                anchorInjectionEnabled,
                domainContext, modelSelection, observation
        );
    }

    private Optional<List<CandidateTemplate>> requestSpringAiCandidates(
            String provider,
            PromptAsset promptAsset,
            String rawQuery,
            JsonNode sessionContext,
            List<MemoryCandidate> memories,
            int candidateCount,
            String rewriteQueryProfile,
            boolean anchorInjectionEnabled,
            JsonNode domainContext,
            Observation observation
    ) {
        if (springAiChatGateway == null) {
            return Optional.empty();
        }
        String userPrompt = prompt.userPrompt(rawQuery, sessionContext, memories, candidateCount,
                rewriteQueryProfile, anchorInjectionEnabled, domainContext);
        if (observation == null) {
            return springAiChatGateway.completeJson(provider, promptAsset.text(), userPrompt)
                    .flatMap(content -> responseParser.parse(content, candidateCount));
        }
        SpringAiChatGateway.Completion completion = springAiChatGateway.completeJsonObserved(
                provider, promptAsset.text(), userPrompt
        );
        if (!completion.attempted()) {
            return Optional.empty();
        }
        observeAttempt(observation, "spring_ai", completion.model(), userPrompt, 1);
        return responseParser.parse(completion.content(), candidateCount);
    }

    private Optional<List<CandidateTemplate>> requestDirectCandidates(
            String provider,
            PromptAsset promptAsset,
            String rawQuery,
            JsonNode sessionContext,
            List<MemoryCandidate> memories,
            int candidateCount,
            String rewriteQueryProfile,
            boolean anchorInjectionEnabled,
            JsonNode domainContext,
            RewriteModelSelection modelSelection,
            Observation observation
    ) {
        boolean openAi = provider.startsWith("openai");
        ChatModelSettings settings = ChatModelSettings.direct(runtimeEnvService, Stage.REWRITE, openAi);
        String model = modelSelection == null ? settings.model() : modelSelection.model();
        String apiKey = modelSelection == null
                ? ChatModelSettings.apiKey(runtimeEnvService, openAi) : modelSelection.apiKey(runtimeEnvService::get);
        String userPrompt = prompt.userPrompt(rawQuery, sessionContext, memories, candidateCount,
                rewriteQueryProfile, anchorInjectionEnabled, domainContext);
        ChatCompletionResult result = httpChatClient.complete(new ChatCompletionRequest(
                Stage.REWRITE,
                provider,
                model,
                settings.baseUrl(),
                apiKey,
                promptAsset.text(),
                userPrompt,
                0.2d,
                settings.maxOutputTokens(),
                REQUEST_TIMEOUT
        ));
        observeAttempt(observation, openAi ? "openai" : "gemini", model, userPrompt, result.httpCalls());
        return result.succeeded() ? responseParser.parse(result.text(), candidateCount) : Optional.empty();
    }

    private void observeAttempt(
            Observation observation, String provider, String model, String userPrompt, int httpCalls
    ) {
        if (observation != null && httpCalls > 0) {
            observation.attempted(provider, model, httpCalls);
            observation.promptMemories = prompt.includedMemories(userPrompt);
        }
    }

    private List<CandidateTemplate> heuristicCandidates(
            String rawQuery,
            JsonNode sessionContext,
            List<MemoryCandidate> memories,
            int candidateCount
    ) {
        String normalizedRaw = normalizeWhitespace(rawQuery);
        String memoryAnchor = memories.isEmpty() ? normalizedRaw : normalizeWhitespace(memories.getFirst().queryText());
        if (memoryAnchor.length() > 140) {
            memoryAnchor = memoryAnchor.substring(0, 140).trim();
        }
        String prevQuestion = sessionContext == null ? "" : safeTrim(sessionContext.path("previous_user_question").asText(""));
        String prevSummary = sessionContext == null ? "" : safeTrim(sessionContext.path("previous_assistant_summary").asText(""));
        String contextPrefix = normalizeWhitespace((prevQuestion + " " + prevSummary).trim());

        List<CandidateTemplate> base = List.of(
                new CandidateTemplate(
                        "explicit_standalone",
                        normalizeWhitespace((contextPrefix.isBlank() ? "" : contextPrefix + " ") + normalizedRaw)
                ),
                new CandidateTemplate(
                        "product_version_anchored",
                        normalizeWhitespace(normalizedRaw + " " + memoryAnchor)
                ),
                new CandidateTemplate(
                        "error_or_task_focused",
                        normalizeWhitespace(normalizedRaw + " 오류 원인 해결 절차")
                )
        );
        List<CandidateTemplate> deduped = new ArrayList<>();
        LinkedHashSet<String> keys = new LinkedHashSet<>();
        for (CandidateTemplate candidate : base) {
            String key = candidate.query().toLowerCase(Locale.ROOT);
            if (!keys.add(key)) {
                continue;
            }
            deduped.add(candidate);
            if (deduped.size() >= candidateCount) {
                break;
            }
        }
        if (deduped.isEmpty()) {
            deduped.add(new CandidateTemplate("explicit_standalone", normalizedRaw));
        }
        return deduped;
    }

    private String safeTrim(String value) {
        return value == null ? "" : value.trim();
    }

    private String normalizeWhitespace(String value) {
        if (value == null) {
            return "";
        }
        return value.replaceAll("\\s+", " ").trim();
    }
}
