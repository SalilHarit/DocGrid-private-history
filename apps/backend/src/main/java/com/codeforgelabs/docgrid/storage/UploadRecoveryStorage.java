package com.codeforgelabs.docgrid.storage;

import java.io.IOException;
import java.util.UUID;

/**
 * Reclaims unpublished upload artifacts.
 *
 * Callers must hold the required object lock and validated
 * recovery claim, and establish that persisted metadata
 * does not reference the object.
 *
 * Successful completion confirms artifact absence.
 * Repeated deletion of absent artifacts must be safe.
 * Unconfirmed deletion must propagate as an I/O failure.
 */
public interface UploadRecoveryStorage {

    void deleteStagedForRecovery(UUID objectId)
            throws IOException;

    void deleteOriginalForRecovery(UUID objectId)
            throws IOException;

    /** Remote providers must verify that the artifact belongs to this attempt. */
    default void deleteOriginalForRecovery(UUID objectId, UUID attemptId)
            throws IOException {
        java.util.Objects.requireNonNull(attemptId);
        deleteOriginalForRecovery(objectId);
    }
}
