package com.codeforgelabs.docgrid.storage.s3;

import java.net.URI;
import java.nio.file.Path;
import java.util.Objects;

public record S3StorageProperties(URI endpoint, String region, Path credentialsFile) {
    public S3StorageProperties {
        Objects.requireNonNull(endpoint);
        Objects.requireNonNull(credentialsFile);
        if (!URI.create("http://127.0.0.1:8333").equals(endpoint)) {
            throw new IllegalArgumentException("Only the local development endpoint is supported");
        }
        if (region == null || region.isBlank()) {
            throw new IllegalArgumentException("Signing region required");
        }
    }
}
