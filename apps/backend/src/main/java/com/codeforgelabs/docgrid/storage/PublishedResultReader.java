package com.codeforgelabs.docgrid.storage;

import java.io.IOException;
import java.util.Optional;
import java.util.UUID;

/** Reads bounded content only when the canonical descriptor and envelope both match. */
public interface PublishedResultReader {
    Optional<ResultContent> readVerified(UUID job, UUID token, UUID documentId, PublishedResult result) throws IOException;
}
