package com.codeforgelabs.docgrid.storage;

import java.io.IOException;
import java.util.UUID;

/**
 * Publishes an attempt-specific result artifact.
 *
 * Publication does not establish database authority.
 * The caller must complete the job using the same lease token.
 */
public interface JobResultStorage {

    PublishedResult publish(
            UUID jobId,
            UUID leaseToken,
            ResultContent content) throws IOException;
}
