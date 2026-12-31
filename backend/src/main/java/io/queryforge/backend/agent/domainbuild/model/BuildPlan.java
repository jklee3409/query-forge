package io.queryforge.backend.agent.domainbuild.model;

import java.math.BigDecimal;
import java.util.List;

/** What an administrator approves. The hash of its JSON changes with every value here, so nothing else can run. */
public record BuildPlan(
        String kind,
        String strategy,
        String llmProvider,
        String llmModel,
        int queriesPerChunk,
        double utilityThreshold,
        double finalScoreThreshold,
        String llmCallUnit,
        List<String> chunkIds,
        Estimate generation,
        Estimate gating
) {

    public static final String PILOT = "pilot";
    public static final String EXPANSION = "expansion";
    public static final String CALL_PER_CHUNK = "chunk";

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
