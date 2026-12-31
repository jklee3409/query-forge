package io.queryforge.backend.agent.domainbuild.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.queryforge.backend.admin.console.runtime.dto.AdminRuntimeOptionsDtos.RuntimeCatalog;
import io.queryforge.backend.admin.console.runtime.service.AdminRuntimeOptionsService;
import io.queryforge.backend.admin.console.runtime.service.ConsoleEnvironment;
import io.queryforge.backend.admin.console.scope.service.ConsoleScopeService;
import io.queryforge.backend.agent.analysis.exception.AnalysisException;
import io.queryforge.backend.agent.domainbuild.configuration.DomainBuildProperties;
import io.queryforge.backend.agent.domainbuild.dto.DomainBuildDtos.PlanChangeRequest;
import io.queryforge.backend.agent.domainbuild.model.BuildApproval;
import io.queryforge.backend.agent.domainbuild.model.BuildPlan;
import io.queryforge.backend.agent.domainbuild.model.BuildPlan.Estimate;
import io.queryforge.backend.agent.domainbuild.model.DomainBuild;
import io.queryforge.backend.agent.domainbuild.repository.DomainBuildRepository;
import io.queryforge.backend.agent.domainbuild.repository.DomainBuildRepository.ChunkSize;
import io.queryforge.backend.rag.provider.usage.model.LlmUsagePolicy;
import io.queryforge.backend.rag.provider.usage.model.LlmUsagePolicy.Price;
import io.queryforge.backend.rag.provider.usage.service.LlmUsageService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static io.queryforge.backend.agent.analysis.exception.AnalysisException.Code.INVALID_ARGUMENT;

/** Chooses the chunks of the paid steps and estimates their calls and cost. */
@Component
@RequiredArgsConstructor
public class DomainBuildPlanner {

    /** English documents with Korean questions. The other strategies are research variants of the same goal. */
    static final String STRATEGY = "C";
    private static final int BYTES_PER_TOKEN = 3;
    /** Document title, glossary terms and the response format that each request carries besides the texts. */
    private static final int OTHER_INPUT_TOKENS = 200;
    private static final int COST_SCALE = 4;
    private static final int MAX_EXCLUDED_PATHS = 20;

    private final DomainBuildRepository repository;
    private final DomainBuildProperties properties;
    private final ConsoleScopeService scopeService;
    private final AdminRuntimeOptionsService runtimeOptions;
    private final LlmUsageService usageService;
    private final ConsoleEnvironment environment;
    private final ObjectMapper objectMapper;

    /** Replaces the plan that waits for an approval. */
    void savePlan(UUID buildId, UUID domainId, PlanChangeRequest change, BuildPlan current) {
        BuildPlan plan = plan(domainId, change, current);
        String json = write(plan);
        repository.closePendingApproval(buildId, "replaced", null);
        repository.insertApproval(buildId, json, sha256(json), Instant.now().plus(properties.approvalValidFor()));
    }

    /** The most chunks one build of the domain can take. */
    int maxChunks(UUID domainId, BuildPlan plan) {
        return unusedChunks(domainId, plan.excludedPaths(), plan.redoOldQuestions(), chunkLimit(plan.kind())).size();
    }

    private BuildPlan plan(UUID domainId, PlanChangeRequest change, BuildPlan current) {
        Optional<DomainBuild> lastReady = repository.findLastReady(domainId);
        String kind = lastReady.isPresent() ? BuildPlan.EXPANSION : BuildPlan.PILOT;
        int queriesPerChunk = between("queriesPerChunk", change.queriesPerChunk(),
                current == null ? properties.queriesPerChunk() : current.queriesPerChunk(),
                properties.maxQueriesPerChunk());
        int limit = chunkLimit(kind);
        int chunkCount = between("chunkCount", change.chunkCount(),
                current == null ? limit : current.chunkIds().size(), limit);
        // Without a plan of its own, a build chooses its chunks as the last finished one of the domain did.
        Optional<BuildPlan> earlier = current != null ? Optional.of(current)
                : lastReady.flatMap(last -> repository.findLatestApproval(last.buildId())).map(BuildApproval::plan);
        List<String> excludedPaths = change.excludedPaths() != null ? excludedPaths(domainId, change.excludedPaths())
                : earlier.map(BuildPlan::excludedPaths).orElse(List.of());
        boolean redoOldQuestions = change.redoOldQuestions() != null ? change.redoOldQuestions()
                : earlier.map(BuildPlan::redoOldQuestions).orElse(false);
        List<ChunkSize> chunks = unusedChunks(domainId, excludedPaths, redoOldQuestions, chunkCount);
        if (chunks.isEmpty()) {
            throw new AnalysisException(INVALID_ARGUMENT,
                    "질의를 만들 청크가 없습니다. 모든 청크에 이미 질의가 있거나, 수집한 문서가 없거나, 모두 제외했습니다.");
        }

        RuntimeCatalog catalog = runtimeOptions.loadRuntimeCatalog();
        String model = change.llmModel() != null && !change.llmModel().isBlank() ? change.llmModel().trim()
                : current != null ? current.llmModel() : runtimeOptions.getRuntimeOptions().defaultLlmModel();
        String provider = runtimeOptions.resolveRewriteModel(model, catalog).provider();
        Price price = usageService.findPrice(model).orElseThrow(() -> new AnalysisException(INVALID_ARGUMENT,
                "모델 " + model + "의 단가가 없어 비용을 계산할 수 없습니다. " + LlmUsagePolicy.FILE
                        + "에 단가를 추가하거나 다른 모델을 고르세요."));

        return new BuildPlan(kind, STRATEGY, provider, model, queriesPerChunk,
                ratio("utilityThreshold", change.utilityThreshold(),
                        current == null ? properties.utilityThreshold() : current.utilityThreshold()),
                ratio("finalScoreThreshold", change.finalScoreThreshold(),
                        current == null ? properties.finalScoreThreshold() : current.finalScoreThreshold()),
                properties.llmCallUnit(),
                excludedPaths,
                redoOldQuestions,
                chunks.stream().map(ChunkSize::chunkId).toList(),
                generationEstimate(chunks, queriesPerChunk, price),
                gatingEstimate(chunks, queriesPerChunk, price));
    }

    private boolean oneCallPerChunk() {
        return BuildPlan.CALL_PER_CHUNK.equals(properties.llmCallUnit());
    }

    /** Two summaries per chunk, in English and in Korean, then the queries. */
    private Estimate generationEstimate(List<ChunkSize> chunks, int queriesPerChunk, Price price) {
        long englishPrompt = promptTokens("summary_extraction/extractive_summary_v1.md");
        long koreanPrompt = promptTokens("summary_extraction/summarize_ko_v1.md");
        long queryPrompt = promptTokens(oneCallPerChunk()
                ? "query_generation/gen_c_chunk_v1.md" : "query_generation/gen_c_v1.md");
        int queryCalls = oneCallPerChunk() ? 1 : queriesPerChunk;
        int queriesPerCall = queriesPerChunk / queryCalls;
        BigDecimal expected = BigDecimal.ZERO;
        BigDecimal max = BigDecimal.ZERO;
        for (ChunkSize chunk : chunks) {
            long text = tokens(chunk.bytes()) + OTHER_INPUT_TOKENS;
            for (boolean upper : new boolean[]{false, true}) {
                int summary = upper ? properties.summary().max() : properties.summary().expected();
                int query = upper ? properties.query().max() : properties.query().expected();
                BigDecimal cost = price.cost(englishPrompt + text, summary)
                        .add(price.cost(koreanPrompt + text + summary, summary))
                        .add(price.cost(queryPrompt + text + 2L * summary, query * queriesPerCall)
                                .multiply(BigDecimal.valueOf(queryCalls)));
                if (upper) {
                    max = max.add(cost);
                } else {
                    expected = expected.add(cost);
                }
            }
        }
        return estimate(chunks.size() * (2 + queryCalls), expected, max);
    }

    /** One self evaluation per call unit. Queries that fail the rules before it need none. */
    private Estimate gatingEstimate(List<ChunkSize> chunks, int queriesPerChunk, Price price) {
        long prompt = promptTokens(oneCallPerChunk() ? "self_eval/quality_gate_v2.md" : "self_eval/quality_gate_v1.md");
        int calls = oneCallPerChunk() ? 1 : queriesPerChunk;
        int queriesPerCall = queriesPerChunk / calls;
        BigDecimal perChunk = BigDecimal.valueOf(calls);
        BigDecimal expected = BigDecimal.ZERO;
        BigDecimal max = BigDecimal.ZERO;
        for (ChunkSize chunk : chunks) {
            long text = prompt + tokens(chunk.bytes()) + OTHER_INPUT_TOKENS;
            expected = expected.add(price.cost(
                    text + properties.summary().expected(), properties.selfEval().expected() * queriesPerCall).multiply(perChunk));
            max = max.add(price.cost(
                    text + properties.summary().max(), properties.selfEval().max() * queriesPerCall).multiply(perChunk));
        }
        return estimate(chunks.size() * calls, expected, max);
    }

    private Estimate estimate(int calls, BigDecimal expectedCost, BigDecimal maxCost) {
        double share = 1 + properties.callMargin();
        return new Estimate(
                calls,
                (int) Math.ceil(calls * share),
                expectedCost.setScale(COST_SCALE, RoundingMode.CEILING),
                maxCost.multiply(BigDecimal.valueOf(share)).setScale(COST_SCALE, RoundingMode.CEILING));
    }

    private List<ChunkSize> unusedChunks(
            UUID domainId, List<String> excludedPaths, boolean redoOldQuestions, int limit) {
        List<String> sourceIds = scopeService.allowedSourceIdsForRun(STRATEGY, domainId);
        return sourceIds.isEmpty() ? List.of()
                : repository.findUnusedChunks(domainId, sourceIds, STRATEGY, excludedPaths, redoOldQuestions, limit);
    }

    /** A path without documents is refused, because a typing error would pay for the documents it should leave out. */
    private List<String> excludedPaths(UUID domainId, List<String> requested) {
        List<String> paths = requested.stream()
                .filter(path -> path != null && !path.isBlank())
                .map(String::trim)
                .map(path -> path.endsWith("/") ? path : path + "/")
                .distinct().sorted().toList();
        if (paths.size() > MAX_EXCLUDED_PATHS) {
            throw new AnalysisException(INVALID_ARGUMENT, "제외할 경로는 " + MAX_EXCLUDED_PATHS + "개까지 적을 수 있습니다.");
        }
        for (String path : paths) {
            if (!path.startsWith("/") || !repository.hasDocumentsUnder(domainId, path)) {
                throw new AnalysisException(INVALID_ARGUMENT, "제외할 경로에 해당하는 문서가 없습니다: " + path
                        + " 문서 주소에서 도메인 뒤의 폴더를 /docs/reference/ 처럼 적으세요.");
            }
        }
        return paths;
    }

    private int chunkLimit(String kind) {
        return BuildPlan.EXPANSION.equals(kind) ? properties.expansionChunks() : properties.pilotChunks();
    }

    private long promptTokens(String path) {
        try {
            return tokens(Files.size(environment.resolveRepoRoot().resolve("configs/prompts").resolve(path)));
        } catch (IOException exception) {
            throw new IllegalStateException("prompt file could not be read: " + path, exception);
        }
    }

    private static long tokens(long bytes) {
        return bytes / BYTES_PER_TOKEN + 1;
    }

    private static int between(String name, Integer value, int defaultValue, int max) {
        if (value == null) {
            return Math.min(defaultValue, max);
        }
        if (value < 1 || value > max) {
            throw new AnalysisException(INVALID_ARGUMENT, name + "는 1 이상 " + max + " 이하여야 합니다.");
        }
        return value;
    }

    private static double ratio(String name, Double value, double defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        if (!(value >= 0 && value <= 1)) {
            throw new AnalysisException(INVALID_ARGUMENT, name + "는 0 이상 1 이하여야 합니다.");
        }
        return value;
    }

    private String write(BuildPlan plan) {
        try {
            return objectMapper.writeValueAsString(plan);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("build plan could not be written", exception);
        }
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
