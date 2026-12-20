package com.codeforgelabs.docgrid.storage;


import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

@Component
@Profile("dev")
public class LocalJobResultStorage {

    public record ResultContent(
            UUID documentId,
            String outcome,
            String text) {
    }


    private static final String NAMESPACE = "job-results";

    private static final String RESULT_NAME = "result.json";

    private static final int MAX_RESULT_BYTES =
            8 * 1024 * 1024;

    private final Path root;
    private final JsonMapper json;

    public LocalJobResultStorage(
            @Value("${docgrid.storage.root}") String root,
            JsonMapper json) {

        this.root = Path.of(root)
                .toAbsolutePath()
                .normalize();

        this.json = Objects.requireNonNull(json);
    }

    /**
     * Publishes one result for one durable job attempt.
     *
     * Publication does not establish database authority.
     * The caller must subsequently complete the job using
     * the same lease token.
     */
    public PublishedResult publish(
            UUID jobId,
            UUID leaseToken,
            ResultContent extraction) throws IOException {

        Objects.requireNonNull(jobId);
        Objects.requireNonNull(leaseToken);
        Objects.requireNonNull(extraction);
        Objects.requireNonNull(extraction.documentId());
        Objects.requireNonNull(extraction.outcome());
        Objects.requireNonNull(extraction.text());

        if (extraction.text().length() > MAX_RESULT_BYTES) {
            throw new IOException(
                    "Result exceeds serialization limit");
        }

        byte[] bytes = json.writeValueAsBytes(
                new ResultEnvelope(
                        1,
                        jobId,
                        leaseToken,
                        extraction.documentId(),
                        extraction.outcome(),
                        extraction.text()));

        if (bytes.length > MAX_RESULT_BYTES) {
            throw new IOException(
                    "Serialized result exceeds storage limit");
        }

        String digest = sha256(bytes);

        if (root.getParent() == null) {
            throw new IOException(
                    "Dedicated storage directory is required");
        }

        ensureDirectory(root);

        Path namespace = root.resolve(NAMESPACE);
        ensureDirectory(namespace);

        Path jobDirectory =
                namespace.resolve(jobId.toString());

        ensureDirectory(jobDirectory);

        Path attemptDirectory =
                jobDirectory.resolve(leaseToken.toString());

        // Exclusive creation establishes ownership of
        // this attempt's filesystem namespace.
        Files.createDirectory(
                attemptDirectory,
                permissions("rwx------"));

        Path temporary =
                attemptDirectory.resolve("result.part");

        Path target =
                attemptDirectory.resolve(RESULT_NAME);

        try (var channel = FileChannel.open(
                temporary,
                java.util.Set.of(
                        StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE,
                        LinkOption.NOFOLLOW_LINKS),
                permissions("rw-------"))) {

            ByteBuffer buffer = ByteBuffer.wrap(bytes);

            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }

            channel.force(true);
        }

        validateDirectories(attemptDirectory);

        Files.move(
                temporary,
                target,
                StandardCopyOption.ATOMIC_MOVE);

        return new PublishedResult(
                keyFor(jobId, leaseToken),
                bytes.length,
                digest);
    }

    public static String keyFor(
            UUID jobId, UUID leaseToken) {

        return NAMESPACE
                + "/" + Objects.requireNonNull(jobId)
                + "/" + Objects.requireNonNull(leaseToken)
                + "/" + RESULT_NAME;
    }

    private void ensureDirectory(Path directory)
            throws IOException {

        validateDirectories(directory);

        Files.createDirectories(
                directory,
                permissions("rwx------"));

        validateDirectories(directory);

        if (!Files.isDirectory(
                directory, LinkOption.NOFOLLOW_LINKS)) {

            throw new IOException(
                    "Result storage directory is unavailable");
        }
    }

    private static void validateDirectories(Path directory)
            throws IOException {

        for (Path current = directory;
             current != null;
             current = current.getParent()) {

            if (Files.notExists(
                    current, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }

            if (!Files.isDirectory(
                    current, LinkOption.NOFOLLOW_LINKS)) {

                throw new IOException(
                        "Result storage requires real directories");
            }
        }
    }

    private FileAttribute<?>[] permissions(String mode) {

        if (root.getFileSystem()
                .supportedFileAttributeViews()
                .contains("posix")) {

            return new FileAttribute<?>[] {
                    PosixFilePermissions.asFileAttribute(
                            PosixFilePermissions.fromString(mode))
            };
        }

        return new FileAttribute<?>[0];
    }

    private static String sha256(byte[] bytes) {

        try {

            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256")
                            .digest(bytes));

        } catch (NoSuchAlgorithmException failure) {

            throw new IllegalStateException(
                    "SHA-256 is required", failure);
        }
    }

    public record PublishedResult(
            String key,
            long sizeBytes,
            String sha256) {
    }

    public record ResultEnvelope(
            int schemaVersion,
            UUID jobId,
            UUID leaseToken,
            UUID documentId,
            String outcome,
            String text) {
    }
}
