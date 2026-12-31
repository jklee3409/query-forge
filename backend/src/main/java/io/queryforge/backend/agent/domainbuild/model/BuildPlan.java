package io.queryforge.backend.agent.domainbuild.model;

import java.math.BigDecimal;
import java.util.List;

/**
 * What an administrator approves. The hash of its JSON changes with every value here, so nothing else can run.
 *
 * @param excludedPaths folders of the document URLs whose chunks get no questions, such as "/docs/reference/kubectl/"
 * @param redoOldQuestions also takes chunks whose questions were made before builds existed. Those questions stay, but
 *                         neither the new memory nor its duplicate check contains them.
 */
public record BuildPlan(
        String kind,
        String strategy,
        String llmProvider,
        String llmModel,
        int queriesPerChunk,
        double utilityThreshold,
        double finalScoreThreshold,
        String llmCallUnit,
        List<String> excludedPaths,
        boolean redoOldQuestions,
        List<String> chunkIds,
        Estimate generation,
        Estimate gating
) {

    public static final String PILOT = "pilot";
    public static final String EXPANSION = "expansion";
    public static final String CALL_PER_CHUNK = "chunk";

    /** Plans from before this value existed exclude nothing. */
    public BuildPlan {
        excludedPaths = excludedPaths == null ? List.of() : List.copyOf(excludedPaths);
    }

    public int queries() {
        return chunkIds.size() * queriesPerChunk;
    }

    /** Plans from before this value existed have none and run one call per question. */
    public boolean oneCallPerChunk() {
        return CALL_PER_CHUNK.equals(llmCallUnit);
    }

    /** {@code maxCalls} is enforced per job. The costs are estimates from the text length and the price table. */
    public record Estimate(int expectedCalls, int maxCalls, BigDecimal expectedCostUsd, BigDecimal maxCostUsd) {
    }
}
