package com.codeforgelabs.docgrid.storage;

import java.io.IOException;
import java.util.UUID;


/**
 * Read-only access to an original document artifact.
 *
 * The caller is responsible for authorization and version resolution.
 * Implementations must validate object identity and expected size.
 *
 * The consumer owns and must close the opened input stream.
 * Reading is deferred until the content stream is opened.
 */
public interface OriginalDocumentReader {

    OriginalContent original(
            UUID objectId,
            String storageKey,
            long expectedSize) throws IOException;
}
