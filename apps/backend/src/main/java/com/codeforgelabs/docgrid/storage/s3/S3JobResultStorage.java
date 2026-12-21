package com.codeforgelabs.docgrid.storage.s3;

import com.codeforgelabs.docgrid.storage.*;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;
import tools.jackson.databind.json.JsonMapper;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;

public final class S3JobResultStorage implements JobResultStorage {
    private final S3Client client;
    private final JsonMapper json;
    public S3JobResultStorage(S3Client client, JsonMapper json) {
        this.client = Objects.requireNonNull(client);
        this.json = Objects.requireNonNull(json);
    }
    @Override
    public PublishedResult publish(UUID jobId, UUID leaseToken, ResultContent content) throws IOException {
        String key = PublishedResult.keyFor(jobId, leaseToken);
        Objects.requireNonNull(content.documentId());
        Objects.requireNonNull(content.outcome());
        Objects.requireNonNull(content.text());
        if (content.text().length() > PublishedResult.MAX_SIZE_BYTES) throw new IOException("Result too large");
        byte[] bytes = json.writeValueAsBytes(new Envelope(1, jobId, leaseToken, content.documentId(), content.outcome(), content.text()));
        if (bytes.length > PublishedResult.MAX_SIZE_BYTES) throw new IOException("Result too large");
        String digest;
        try { digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
        try {
            client.putObject(r -> r.bucket("docgrid-results").key(key).ifNoneMatch("*").contentType("application/json"), RequestBody.fromBytes(bytes));
        } catch (SdkException e) { throw new IOException("Result publication unconfirmed", e); }
        return new PublishedResult(key, bytes.length, digest);
    }
    public record Envelope(int schemaVersion, UUID jobId, UUID leaseToken, UUID documentId, String outcome, String text) {}
}