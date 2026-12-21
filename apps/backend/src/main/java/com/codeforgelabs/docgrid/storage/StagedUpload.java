package com.codeforgelabs.docgrid.storage;

import java.nio.file.Path;

/**
 * Owns a locally staged upload used for bounded PDF validation.
 *
 * The path is a local scratch location, not a durable object key.
 * The handle must not be used after closing.
 *
 * Closing releases staging resources without deleting an
 * already promoted original.
 */
public interface StagedUpload extends AutoCloseable {

    Path path();

    long size();

    byte[] digest();

    @Override
    void close();
}
