package com.codeforgelabs.docgrid.document.application;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import com.codeforgelabs.docgrid.document.persistence.UploadAttemptRepository;

@Service
@Profile("dev")
public class UploadRecoveryWorker {

    private static final Logger log =
            LoggerFactory.getLogger(UploadRecoveryWorker.class);

    private static final int BATCH_LIMIT = 25;

    private final UploadAttemptRepository attempts;
    private final UploadRecoveryCoordinator coordinator;

    public UploadRecoveryWorker(
            UploadAttemptRepository attempts,
            UploadRecoveryCoordinator coordinator) {
        this.attempts = attempts;
        this.coordinator = coordinator;
    }

    public record BatchResult(
            int discovered,
            int reclaimed,
            int notReclaimed,
            int failed) {}

    public BatchResult runBatch() {
        var candidates = attempts.findRecoveryCandidates(BATCH_LIMIT);

        int reclaimed = 0;
        int notReclaimed = 0;
        int failed = 0;

        for (var candidate : candidates) {
            try {
                if (attempts.reconcileExpiredExhaustedClaim(
                        candidate.attemptId())) {
                    notReclaimed++;
                    continue;
                }

                boolean recovered = coordinator.recover(
                        candidate.attemptId(),
                        candidate.objectId(),
                        candidate.storageKey());

                if (recovered) {
                    reclaimed++;
                } else {
                    notReclaimed++;
                }
            } catch (RuntimeException exception) {
                failed++;

                log.error(
                        "Recovery failed for attempt {}",
                        candidate.attemptId(),
                        exception);
            }
        }

        return new BatchResult(
                candidates.size(),
                reclaimed,
                notReclaimed,
                failed);
    }
}