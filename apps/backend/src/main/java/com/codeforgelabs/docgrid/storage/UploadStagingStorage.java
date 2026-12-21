package com.codeforgelabs.docgrid.storage;

import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;

/**
 * Stages and publishes originals under an object identity.
 *
 * Callers must establish durable attempt ownership before
 * staging and retain the appropriate lock and claim while
 * promoting.
 *
 * Promotion does not itself publish document metadata.
 */
public interface UploadStagingStorage {

    void prepareNewObject(UUID objectId) throws IOException;

    StagedUpload stage(
            InputStream input,
            long maxBytes,
            UUID objectId) throws IOException;

    String promote(
            StagedUpload staged,
            UUID objectId) throws IOException;
}
