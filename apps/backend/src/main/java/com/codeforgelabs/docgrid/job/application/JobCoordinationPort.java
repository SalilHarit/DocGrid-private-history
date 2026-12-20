package com.codeforgelabs.docgrid.job.application;


import java.util.Optional;
import java.util.UUID;

/**
 * Coordination operations required by job execution.
 * Durable state remains owned by the coordinator.
 */
public interface JobCoordinationPort {

    Optional<JobClaim> claimNext(String workerId);

    boolean heartbeat(UUID jobId, UUID token);

    boolean complete(UUID jobId, UUID token, String resultKey);

    boolean fail(UUID jobId, UUID token, String errorCode, boolean retryable);

    boolean acknowledgeCancellation(UUID jobId, UUID token);
}
