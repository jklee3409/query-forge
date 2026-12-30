package io.queryforge.backend.admin.console.jobs.model;

/**
 * Limits of a job that a person approved. The pipeline refuses calls beyond {@code maxLlmCalls}, counted over all attempts.
 * Queries the job already paid for stay when it fails or is cancelled, so the next attempt reuses them.
 */
public record ApprovedLlmJob(int maxLlmCalls, int maxRetries) {
}
