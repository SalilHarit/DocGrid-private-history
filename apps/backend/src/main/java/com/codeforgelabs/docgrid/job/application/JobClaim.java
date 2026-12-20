package com.codeforgelabs.docgrid.job.application;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Immutable description of a committed execution attempt.
 * Possession of this record does not establish a live lease.
 */
public record JobClaim(
        UUID jobId,
        UUID documentId,
        UUID versionId,
        UUID workspaceId,
        UUID ownerId,
        String type,
        String processorVersion,
        int attemptNumber,
        UUID leaseToken,
        OffsetDateTime leaseUntil) {
}
