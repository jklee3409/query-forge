package io.queryforge.backend.agent.domainbuild.model;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

public record DomainBuild(
        UUID buildId,
        UUID domainId,
        String requestKey,
        String status,
        String failedStep,
        String errorCode,
        String errorMessage,
        UUID generationBatchId,
        UUID gatingBatchId,
        String createdBy,
        Instant createdAt,
        Instant updatedAt,
        Instant finishedAt
) {

    public static final String REGISTERED = "registered";
    public static final String COLLECTING = "collecting";
    public static final String WAITING_APPROVAL = "waiting_approval";
    public static final String GENERATING = "generating";
    public static final String GATING = "gating";
    public static final String BUILDING_MEMORY = "building_memory";
    public static final String READY = "ready";
    public static final String FAILED = "failed";
    public static final String CANCELLED = "cancelled";
    public static final String EXPIRED = "expired";

    private static final Set<String> FINISHED = Set.of(READY, FAILED, CANCELLED, EXPIRED);

    public boolean finished() {
        return FINISHED.contains(status);
    }
}
