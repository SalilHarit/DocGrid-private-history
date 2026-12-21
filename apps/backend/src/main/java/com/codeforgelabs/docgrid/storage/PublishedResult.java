package com.codeforgelabs.docgrid.storage;

import java.util.Objects;
import java.util.UUID;

public record PublishedResult(
        String key,
        long sizeBytes,
        String sha256) {

    public static final long MAX_SIZE_BYTES = 8L * 1024 * 1024;

    /** Canonical artifact key for a single job attempt. */
    public static String keyFor(UUID jobId, UUID leaseToken) {
        return "job-results/" + Objects.requireNonNull(jobId)
                + "/" + Objects.requireNonNull(leaseToken)
                + "/result.json";
    }

    public PublishedResult {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException(
                    "Result key is required");
        }

        if (sizeBytes < 1 || sizeBytes > MAX_SIZE_BYTES) {
            throw new IllegalArgumentException(
                    "Invalid result size");
        }

        if (sha256 == null || !sha256.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException(
                    "Invalid result SHA-256");
        }
    }
}
