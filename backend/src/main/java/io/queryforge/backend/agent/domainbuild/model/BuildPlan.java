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
        List<String> chunkIds,
        Estimate generation,
        Estimate gating
) {

    public static final String PILOT = "pilot";
    public static final String EXPANSION = "expansion";

    public int queries() {
        return chunkIds.size() * queriesPerChunk;
    }

    /** {@code maxCalls} is enforced per job. The costs are estimates from the text length and the price table. */
    public record Estimate(int expectedCalls, int maxCalls, BigDecimal expectedCostUsd, BigDecimal maxCostUsd) {
    }
}
