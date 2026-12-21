package com.codeforgelabs.docgrid.storage;

import java.io.IOException;
import java.util.UUID;

/** Verify the attempt artifact before persisting a remote completion. */
public interface PublishedResultVerifier {
    boolean verify(UUID job, UUID token, UUID documentId, PublishedResult result) throws IOException;
}
