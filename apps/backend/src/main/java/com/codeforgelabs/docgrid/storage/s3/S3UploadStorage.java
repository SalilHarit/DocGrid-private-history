package com.codeforgelabs.docgrid.storage.s3;

import com.codeforgelabs.docgrid.storage.LocalUploadStorage;
import com.codeforgelabs.docgrid.storage.StagedUpload;
import com.codeforgelabs.docgrid.storage.UploadRecoveryStorage;
import com.codeforgelabs.docgrid.storage.UploadStagingStorage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

/**
 * Single-host staging and attempt-owned publication to local S3.
 * The existing database claim and object lock must surround promotion/recovery.
 * No unconditional overwrite or unconditional delete is used by this adapter.
 */
public final class S3UploadStorage implements UploadStagingStorage, UploadRecoveryStorage {
    private static final String BUCKET = "docgrid-originals";
    private static final String OWNER = "upload-attempt-id";
    private final Path root;
    private final LocalUploadStorage staging;
    private final S3Client api;
    private final S3Client recovery;

    public S3UploadStorage(String root, S3Client api, S3Client recovery) {
        this.root = Path.of(root).toAbsolutePath().normalize();
        this.staging = new LocalUploadStorage(this.root.toString());
        this.api = Objects.requireNonNull(api);
        this.recovery = Objects.requireNonNull(recovery);
    }

    @Override
    public void prepareNewObject(UUID objectId) throws IOException {
        staging.prepareNewObject(objectId);
        if (head(key(objectId)) != null) {
            throw new FileAlreadyExistsException("Generated remote object identity is not unused");
        }
    }

    @Override
    public StagedUpload stage(InputStream input, long maxBytes, UUID objectId)
            throws IOException {
        return staging.stage(input, maxBytes, objectId);
    }

    @Override
    public String promote(StagedUpload staged, UUID objectId) throws IOException {
        throw new IOException("Remote promotion requires a durable attempt identity");
    }

    @Override
    public String promote(StagedUpload staged, UUID objectId, UUID attemptId)
            throws IOException {
        Objects.requireNonNull(attemptId);
        staging.validateStagedUpload(staged, objectId);
        if (staged.size() < 1 || staged.digest().length != 32) {
            throw new IOException("Invalid staging descriptor");
        }
        String key = key(objectId);
        String digest = HexFormat.of().formatHex(staged.digest());
        var request = PutObjectRequest.builder().bucket(BUCKET).key(key)
                .ifNoneMatch("*").contentType("application/pdf")
                .metadata(Map.of(OWNER, attemptId.toString(), "sha256", digest))
                .build();

        // A process may die, or the server may finish a PUT after a client timeout.
        // Keep this local exclusive marker until a definitive response/ownership proof.
        // A missing object with a pending marker cannot be declared reclaimed.
        Path pending = pending(objectId, attemptId);
        Files.createFile(pending);
        try {
            api.putObject(request, RequestBody.fromFile(staged.path()));
        } catch (SdkException failure) {
            throw new IOException("Original publication not confirmed", failure);
        }
        // Positive response to our single attempt ends the ambiguity.
        Files.delete(pending);
        return key;
    }

    @Override
    public void deleteStagedForRecovery(UUID objectId) throws IOException {
        staging.deleteStagedForRecovery(objectId);
    }

    @Override
    public void deleteOriginalForRecovery(UUID objectId) throws IOException {
        throw new IOException("Remote recovery requires a durable attempt identity");
    }

    @Override
    public void deleteOriginalForRecovery(UUID objectId, UUID attemptId) throws IOException {
        Objects.requireNonNull(attemptId);
        String key = key(objectId);
        Path pending = pending(objectId, attemptId);
        HeadObjectResponse existing = head(key);
        if (existing == null) {
            if (!Files.notExists(pending, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Original publication may still be in flight; reconciliation required");
            }
            return;
        }

        if (!attemptId.toString().equals(existing.metadata().get(OWNER))) {
            throw new IOException("Remote original does not belong to this upload attempt");
        }

        String etag = existing.eTag();
        if (etag == null || etag.isBlank() || etag.equals("*")) {
            throw new IOException("Remote original has no usable ETag");
        }

        // Ownership is now visible; the single conditional PUT has completed.
        // Removing the marker before delete makes a crash after delete recoverable.
        Files.deleteIfExists(pending);
        try {
            recovery.deleteObject(DeleteObjectRequest.builder().bucket(BUCKET)
                    .key(key).ifMatch(etag).build());
        } catch (SdkException failure) {
            throw new IOException("Conditional recovery deletion not confirmed", failure);
        }
        if (head(key) != null) {
            throw new IOException("Recovery cannot confirm remote original absence");
        }
    }

    private HeadObjectResponse head(String key) throws IOException {
        try {
            return api.headObject(HeadObjectRequest.builder().bucket(BUCKET).key(key).build());
        } catch (S3Exception failure) {
            if (failure.statusCode() == 404) {
                return null;
            }
            throw new IOException("Remote original state cannot be established", failure);
        } catch (SdkException failure) {
            throw new IOException("Remote original state cannot be established", failure);
        }
    }

    private static String key(UUID objectId) {
        return Objects.requireNonNull(objectId) + "/original.pdf";
    }

    private Path pending(UUID objectId, UUID attemptId) {
        return root.resolve(".s3-pending-" + objectId + "-" + attemptId);
    }
}
