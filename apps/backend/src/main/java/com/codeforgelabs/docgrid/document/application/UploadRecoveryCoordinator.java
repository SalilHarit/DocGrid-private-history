package com.codeforgelabs.docgrid.document.application;

import java.io.IOException;
import java.time.Duration;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.codeforgelabs.docgrid.document.persistence.UploadAttemptRepository;
import com.codeforgelabs.docgrid.storage.UploadRecoveryStorage;
import com.codeforgelabs.docgrid.storage.ObjectFileLock;

@Service
@Profile("dev")
public class UploadRecoveryCoordinator {
    private static final Logger log =
            LoggerFactory.getLogger(UploadRecoveryCoordinator.class);

    private static final Duration RECOVERY_LEASE = Duration.ofMinutes(5);

    private final UploadAttemptRepository attempts;
    private final UploadRecoveryStorage storage;
    private final ObjectFileLock objectFileLock;
    private final TransactionTemplate transaction;

    public UploadRecoveryCoordinator(
            UploadAttemptRepository attempts,
            UploadRecoveryStorage storage,
            ObjectFileLock objectFileLock,
            PlatformTransactionManager transactionManager) {
        this.attempts = attempts;
        this.storage = storage;
        this.objectFileLock = objectFileLock;

        this.transaction = new TransactionTemplate(transactionManager);
        transaction.setPropagationBehavior(
                TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(
                TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(30);
    }

    /**
     * Returns true only when this invocation commits a RECLAIMED transition.
     * The caller supplies identity from an existing upload-attempt record.
     */
    public boolean recover(
            UUID attemptId, UUID objectId, String storageKey) {
        Long claimToken = attempts.claimForRecovery(
                attemptId, objectId, storageKey, RECOVERY_LEASE);

        if (claimToken == null) {
            return false;
        }

        try (var ignored = objectFileLock.acquire(objectId)) {
            return Boolean.TRUE.equals(transaction.execute(status -> {
                if (!attempts.lockActiveRecoveryClaim(
                        attemptId, objectId, storageKey, claimToken)) {
                    return false;
                }

                if (attempts.hasPersistedObject(objectId, storageKey)) {
                    boolean terminalized = attempts.markRecoveryFailed(
                            attemptId,
                            claimToken,
                            "PERSISTED_METADATA_CONFLICT");

                    if (!terminalized) {
                        log.warn(
                                "Recovery conflict claim no longer active for attempt {}",
                                attemptId);
                    } else {
                        log.error(
                                "Recovery terminalized: persisted metadata exists for object {}",
                                objectId);
                    }

                    return false;
                }

                try {
                    storage.deleteStagedForRecovery(objectId);
                    storage.deleteOriginalForRecovery(objectId, attemptId);
                } catch (IOException failure) {
                    throw new RecoveryIoFailure(failure);
                }

                if (!attempts.markReclaimed(attemptId, claimToken)) {
                    throw new IllegalStateException(
                            "Recovery claim expired during cleanup");
                }

                return true;
            }));
        } catch (IOException | RecoveryIoFailure failure) {
            log.warn("Recovery cleanup failed for object {}", objectId, failure);

            var outcome = attempts.recordRecoveryIoFailure(
                    attemptId, claimToken);

            switch (outcome) {
                case RETRY_SCHEDULED ->
                        log.info("Recovery retry scheduled for attempt {}", attemptId);
                case TERMINALIZED ->
                        log.error("Recovery I/O attempts exhausted for attempt {}", attemptId);
                case STALE_CLAIM ->
                        log.warn("Recovery claim no longer active for attempt {}", attemptId);
            }

            return false;
        }
    }

    private static final class RecoveryIoFailure extends RuntimeException {
        RecoveryIoFailure(IOException cause) {
            super(cause);
        }
    }
}
