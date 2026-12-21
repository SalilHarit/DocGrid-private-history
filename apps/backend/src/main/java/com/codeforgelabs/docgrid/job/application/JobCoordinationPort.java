package com.codeforgelabs.docgrid.job.application;


import com.codeforgelabs.docgrid.storage.PublishedResult;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Coordination operations required by job execution.
 * Durable state remains owned by the coordinator.
 */
public interface JobCoordinationPort {

    String NATIVE_PROCESSOR = "native-pdf-v1";
    String OCR_PROCESSOR = "ocr-pdf-v1";

    Optional<JobClaim> claimNext(String workerId);

    /**
     * Capability negotiation is opt-in; legacy implementations must not
     * silently claim work they cannot route safely.
     */
    default Optional<JobClaim> claimNext(String workerId, Set<String> processors) {
        Set<String> supported = validateProcessors(processors);
        if (!supported.equals(Set.of(NATIVE_PROCESSOR))) {
            throw new UnsupportedOperationException("Processor routing is not supported");
        }
        return claimNext(workerId);
    }

    static Set<String> validateProcessors(Set<String> processors) {
        if (processors == null || processors.isEmpty()
                || processors.size() > 2
                || processors.stream().anyMatch(p ->
                    !NATIVE_PROCESSOR.equals(p) && !OCR_PROCESSOR.equals(p))) {
            throw new IllegalArgumentException("Unsupported processor capabilities");
        }
        return Set.copyOf(processors);
    }

    boolean heartbeat(UUID jobId, UUID token);

    /**
     * Commits the attempt-specific result descriptor under a live lease.
     * A stale or lost lease returns false without changing job state.
     */
    boolean complete(UUID jobId, UUID token, PublishedResult result);

    boolean fail(UUID jobId, UUID token, String errorCode, boolean retryable);

    boolean acknowledgeCancellation(UUID jobId, UUID token);
}
