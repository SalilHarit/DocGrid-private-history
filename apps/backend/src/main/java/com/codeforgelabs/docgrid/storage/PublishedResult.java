package com.codeforgelabs.docgrid.storage;

public record PublishedResult(
        String key,
        long sizeBytes,
        String sha256) {
}
