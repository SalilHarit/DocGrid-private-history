package com.codeforgelabs.docgrid.storage.s3;

import com.codeforgelabs.docgrid.storage.*;
import java.io.IOException;
import java.util.UUID;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.s3.S3Client;

public final class S3OriginalDocumentReader implements OriginalDocumentReader {
    private final S3Client client;
    public S3OriginalDocumentReader(S3Client client) {
        this.client = java.util.Objects.requireNonNull(client);
    }
    @Override
    public OriginalContent original(UUID objectId, String key, long expectedSize) throws IOException {
        if (objectId == null || !(objectId + "/original.pdf").equals(key) || expectedSize < 1) {
            throw new IOException("Invalid original descriptor");
        }
        try {
            var head = client.headObject(r -> r.bucket("docgrid-originals").key(key));
            if (head.contentLength() != expectedSize) throw new IOException("Original size mismatch");
        } catch (SdkException e) {
            throw new IOException("Original unavailable", e);
        }
        return () -> {
            try {
                var stream = client.getObject(r -> r.bucket("docgrid-originals").key(key));
                if (stream.response().contentLength() != expectedSize) {
                    stream.abort();
                    throw new IOException("Original size mismatch");
                }
                return stream;
            } catch (SdkException e) {
                throw new IOException("Original unavailable", e);
            }
        };
    }
}