package com.codeforgelabs.docgrid.storage;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
@Profile("dev")
@ConditionalOnProperty(name = "docgrid.storage.provider", havingValue = "local", matchIfMissing = true)
public class LocalUploadStorage implements OriginalDocumentReader, UploadStagingStorage, UploadRecoveryStorage {
    private static final Logger log = LoggerFactory.getLogger(LocalUploadStorage.class);
    private static final int BUFFER_SIZE = 64 * 1024;
    private static final String ORIGINAL_NAME = "original.pdf";

    private final Path root;

    public LocalUploadStorage(@Value("${docgrid.storage.root}") String root) {
        this.root = Path.of(root).toAbsolutePath().normalize();
    }


    @Override
    public void prepareNewObject(UUID objectId) throws IOException {

        ensureRoot();

        // Do not establish durable ownership over a pre-existing
        // or inaccessible filesystem artifact.
        if (!Files.notExists(
                    stagingPath(objectId), LinkOption.NOFOLLOW_LINKS)
                || !Files.notExists(
                    root.resolve(objectId.toString()),
                    LinkOption.NOFOLLOW_LINKS)) {

            throw new FileAlreadyExistsException(
                    "Generated upload identity is not unused");
        }
    }

    private Path stagingPath(UUID objectId) {
        return root.resolve(".upload-" + objectId + ".part");
    }

    /**
     * Creates staging bytes under an already-registered object identity.
     * The caller is responsible for holding the object lock.
     */
    @Override
    public StagedUpload stage(
            InputStream input, long maxBytes, UUID objectId)
            throws IOException {

        ensureRoot();

        Path staged = stagingPath(objectId);

        // Never truncate or overwrite an existing staging artifact.
        Files.createFile(staged, permissions("rw-------"));

        return writeStaged(input, maxBytes, staged);
    }

    private StagedUpload writeStaged(
            InputStream input, long maxBytes, Path staged)
            throws IOException {

        MessageDigest digest = sha256();
        long size = 0;
        try {
            try (var output = Files.newOutputStream(staged, java.nio.file.StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                byte[] buffer = new byte[BUFFER_SIZE];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    size += read;
                    if (size > maxBytes) {
                        throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "PDF exceeds the file size limit");
                    }
                    digest.update(buffer, 0, read);
                    output.write(buffer, 0, read);
                }
            }
            return new LocalStagedUpload(staged, size, digest.digest());
        } catch (IOException | RuntimeException failure) {
            delete(staged);
            throw failure;
        }
    }

    /**
     * Check that a remote adapter is consuming our actual scratch handle, not
     * an arbitrary caller-supplied path. The caller holds the object lock.
     */
    public void validateStagedUpload(StagedUpload staged, UUID objectId) throws IOException {
        if (!(staged instanceof LocalStagedUpload local)
                || !stagingPath(objectId).equals(local.path())) {
            throw new IOException("Staging handle does not belong to the object");
        }
        validateOriginal(local.path(), local.size());
    }

    @Override
    public String promote(StagedUpload staged, UUID objectId, UUID attemptId)
            throws IOException {
        java.util.Objects.requireNonNull(attemptId);
        return promote(staged, objectId);
    }

    @Override
    public String promote(StagedUpload staged, UUID objectId) throws IOException {

        if (!(staged instanceof LocalStagedUpload local)
                || !stagingPath(objectId).equals(local.path())) {
            throw new IOException(
                    "Staging handle does not belong to the object");
        }

        Path directory = root.resolve(objectId.toString());
        Files.createDirectory(directory, permissions("rwx------"));
        Path target = directory.resolve(ORIGINAL_NAME);
        try {
            Files.move(local.path(), target, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException failure) {
            delete(target);
            delete(directory);
            throw failure;
        }
        return keyFor(objectId);
    }

    /**
     * Reclaims only the deterministic staging path for a validated claim.
     * The caller must hold the object lock and active recovery claim.
     */
    @Override
    public void deleteStagedForRecovery(UUID objectId)
            throws IOException {

        validateDirectories(root);

        Path staged = stagingPath(objectId);

        if (Files.exists(staged, LinkOption.NOFOLLOW_LINKS)) {

            var attributes = Files.readAttributes(
                    staged,
                    BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);

            if (!attributes.isRegularFile()) {
                throw new IOException(
                        "Staging recovery target is not a regular file");
            }

            Files.deleteIfExists(staged);
        }

        if (!Files.notExists(staged, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(
                    "Recovery cannot confirm staging file absence");
        }
    }

    @Override
    public OriginalContent original(UUID objectId, String storageKey, long expectedSize) throws IOException {
        if (!keyFor(objectId).equals(storageKey)) {
            throw new IOException("Original storage key does not match its object");
        }
        Path path = root.resolve(objectId.toString()).resolve(ORIGINAL_NAME);
        validateOriginal(path, expectedSize);
        return () -> {
            validateOriginal(path, expectedSize);
            return Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS);
        };
    }

    public void discardOriginal(UUID objectId) {
        Path directory = root.resolve(objectId.toString());
        delete(directory.resolve(ORIGINAL_NAME));
        delete(directory);
    }

    /**
     * Removes an unpublished original during fenced recovery.
     * The caller must hold the object file lock and a validated DB row lock.
     * Unlike discardOriginal, deletion failures propagate to the caller.
     */
    @Override
    public void deleteOriginalForRecovery(UUID objectId, UUID attemptId)
            throws IOException {
        java.util.Objects.requireNonNull(attemptId);
        deleteOriginalForRecovery(objectId);
    }

    @Override
    public void deleteOriginalForRecovery(UUID objectId) throws IOException {
        Path directory = root.resolve(objectId.toString());
        validateDirectories(directory);

        Path original = directory.resolve(ORIGINAL_NAME);

        if (Files.exists(original, LinkOption.NOFOLLOW_LINKS)) {
            var attributes = Files.readAttributes(
                    original, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);

            if (!attributes.isRegularFile()) {
                throw new IOException("Recovery target is not a regular file");
            }
        }

        Files.deleteIfExists(original);

        if (!Files.notExists(original, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(
                    "Recovery cannot confirm original file absence");
        }

        Files.deleteIfExists(directory);
    }
    private void ensureRoot() throws IOException {
        if (root.getParent() == null) {
            throw new IOException("A dedicated upload storage directory is required");
        }
        validateDirectories(root);
        Files.createDirectories(root, permissions("rwx------"));
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileAlreadyExistsException("Upload storage directory is unavailable");
        }
    }

    private static void validateOriginal(Path path, long expectedSize) throws IOException {
        validateDirectories(path.getParent());
        var file = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!file.isRegularFile() || file.size() != expectedSize) {
            throw new IOException("Original is unavailable or has an unexpected size");
        }
    }

    private static void validateDirectories(Path directory) throws IOException {
        for (Path current = directory; current != null; current = current.getParent()) {
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Upload storage requires a real directory");
            }
        }
    }

    private static String keyFor(UUID objectId) {
        return objectId + "/" + ORIGINAL_NAME;
    }

    private FileAttribute<?>[] permissions(String mode) {
        if (root.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            return new FileAttribute<?>[] {PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(mode))};
        }
        return new FileAttribute<?>[0];
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 is required by the Java runtime", failure);
        }
    }

    private static void delete(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException failure) {
            log.warn("Upload file cleanup requires local reconciliation");
        }
    }

    private record LocalStagedUpload(Path path, long size, byte[] digest) implements StagedUpload {
        @Override
        public void close() {
            delete(path);
        }
    }
}
