package io.queryforge.backend.agent.domainbuild.model;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.UUID;

/** Named after the build status during which it runs. */
public record BuildStep(
        String name,
        String status,
        UUID pipelineRunId,
        UUID llmJobId,
        JsonNode result,
        String errorMessage,
        Instant startedAt,
        Instant finishedAt
) {
}
