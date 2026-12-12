package com.scheduler.api.dto;

/**
 * Aggregate counts of non-deleted jobs grouped by lifecycle status.
 *
 * <p>For {@code ROLE_USER}, counts are strictly scoped to jobs owned by the caller.
 * For {@code ROLE_ADMIN}, counts reflect all non-deleted system jobs including
 * legacy ownerless ({@code owner_id IS NULL}) jobs.
 */
public record JobSummaryResponse(
        long totalJobs,
        long created,
        long waiting,
        long ready,
        long running,
        long completed,
        long failed,
        long cancelled
) {
}
