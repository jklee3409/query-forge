package io.queryforge.backend.agent.domainbuild.model;

import java.time.Instant;
import java.util.UUID;

public record BuildApproval(
        UUID approvalId,
        String status,
        BuildPlan plan,
        String planHash,
        Instant expiresAt,
        String decidedBy,
        Instant decidedAt
) {
}
