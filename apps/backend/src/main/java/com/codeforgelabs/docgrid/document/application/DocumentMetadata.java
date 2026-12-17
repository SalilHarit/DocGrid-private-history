package com.codeforgelabs.docgrid.document.application;

import java.time.OffsetDateTime;
import java.util.UUID;

public record DocumentMetadata(UUID id, UUID versionId, String title, String sha256, long sizeBytes,
        OffsetDateTime createdAt, boolean duplicateDetected) {}
