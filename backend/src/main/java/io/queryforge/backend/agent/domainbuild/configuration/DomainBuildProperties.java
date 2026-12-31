package io.queryforge.backend.agent.domainbuild.configuration;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Defaults and limits of a build. An administrator can change the values of the approved plan within the limits.
 *
 * @param pilotChunks     documents parts of the first build of a domain, also its maximum
 * @param expansionChunks the same for the builds after a finished one
 * @param callMargin      share of extra calls a job may use for retries, such as 0.2
 * @param llmCallUnit     "chunk" writes and grades all questions of a chunk in one call each, "query" one by one
 * @param shortQueryTypes question types with the short length limit of the rule filter
 * @param minScores       lowest score of each item that passes the self evaluation
 * @param adminBaseUrl    where the approval screen is, shown to MCP clients
 */
@ConfigurationProperties(prefix = "query-forge.build")
public record DomainBuildProperties(
        boolean schedulerEnabled,
        Duration pollInterval,
        Duration approvalValidFor,
        int pilotChunks,
        int expansionChunks,
        int queriesPerChunk,
        int maxQueriesPerChunk,
        double callMargin,
        int maxRetries,
        int llmRpm,
        double utilityThreshold,
        double finalScoreThreshold,
        String llmCallUnit,
        List<String> shortQueryTypes,
        Map<String, Integer> minScores,
        Tokens summary,
        Tokens query,
        Tokens selfEval,
        String adminBaseUrl
) {

    /** Output tokens of one call: the assumption behind the expected cost, and the limit sent to the model. */
    public record Tokens(int expected, int max) {
    }
}
