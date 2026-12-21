package com.codeforgelabs.docgrid.job.application;


import com.codeforgelabs.docgrid.storage.PublishedResult;

import java.util.Optional;
import java.util.UUID;

/**
 * Coordination operations required by job execution.
 * Durable state remains owned by the coordinator.
 */
public interface JobCoordinationPort {

    Optional<JobClaim> claimNext(String workerId);

    boolean heartbeat(UUID jobId, UUID token);

    /**
     * Commits the attempt-specific result descriptor under a live lease.
     * A stale or lost lease returns false without changing job state.
     */
    boolean complete(UUID jobId, UUID token, PublishedResult result);

    boolean fail(UUID jobId, UUID token, String errorCode, boolean retryable);

    boolean acknowledgeCancellation(UUID jobId, UUID token);
}
