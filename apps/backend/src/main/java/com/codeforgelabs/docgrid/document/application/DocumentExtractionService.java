package com.codeforgelabs.docgrid.document.application;

import com.codeforgelabs.docgrid.processing.DocumentProcessor;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.FileSystemException;
import java.time.Duration;
import java.util.UUID;
import com.codeforgelabs.docgrid.processing.ExtractionCapacity;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import com.codeforgelabs.docgrid.processing.ProcessingFailure;
import com.codeforgelabs.docgrid.processing.ProcessingFailure.Code;
import org.springframework.stereotype.Service;


@Service
@Profile("dev")
public class DocumentExtractionService implements ReservedDocumentExtraction {

    private static final Logger log =
            LoggerFactory.getLogger(DocumentExtractionService.class);

    private static final long MAX_INPUT_BYTES =
            50L * 1024 * 1024;

    private final DocumentReadService documents;
    private final DocumentProcessor processor;
    private final DocumentProcessor.Limits limits;
    private final ExtractionCapacity capacity;

    public DocumentExtractionService(
            DocumentReadService documents,
            DocumentProcessor processor,
            @Value("${docgrid.extraction.max-pages:100}")
            int maxPages,
            @Value("${docgrid.extraction.max-text-bytes:1048576}")
            int maxTextBytes,
            @Value("${docgrid.extraction.timeout-seconds:30}")
            long timeoutSeconds,
            ExtractionCapacity capacity) {

        this.documents = documents;
        this.processor = processor;

        this.limits = new DocumentProcessor.Limits(
                maxPages,
                maxTextBytes,
                Duration.ofSeconds(timeoutSeconds));

        this.capacity = java.util.Objects.requireNonNull(capacity);
    }

    public Extraction extract(String username, UUID documentId) {

        requireNoActiveTransaction();

        var original = documents.download(username, documentId);

        validateInput(original);

        try (var reservation = reserveOrReject()) {

            return reservation.execute(
                    capacity,
                    () -> extractOriginal(documentId, original));
        }
    }

    public Extraction extractVersion(
            UUID documentId,
            UUID versionId,
            UUID workspaceId,
            UUID ownerId) {

        requireNoActiveTransaction();

        var original = documents.downloadVersion(
                documentId, versionId, workspaceId, ownerId);

        validateInput(original);

        try (var reservation = reserveOrReject()) {

            return reservation.execute(
                    capacity,
                    () -> extractOriginal(documentId, original));
        }
    }

    /**
     * Consumes a reservation acquired before claiming a durable job.
     * The caller remains responsible for closing an unused reservation.
     */
    @Override
    public Extraction extractReservedVersion(
            UUID documentId,
            UUID versionId,
            UUID workspaceId,
            UUID ownerId,
            ExtractionCapacity.Reservation reservation) {

        return reservation.execute(capacity, () -> {

            requireNoActiveTransaction();

            var original = documents.downloadVersion(
                    documentId, versionId, workspaceId, ownerId);

            validateInput(original);

            return extractOriginal(documentId, original);
        });
    }

    private ExtractionCapacity.Reservation reserveOrReject() {

        return capacity.tryReserve().orElseThrow(() ->
                new ProcessingFailure(
                        Code.CAPACITY_UNAVAILABLE,
                        "Extraction capacity is temporarily unavailable"));
    }

    private static void requireNoActiveTransaction() {

        if (TransactionSynchronizationManager
                .isActualTransactionActive()) {

            throw new IllegalStateException(
                    "Extraction must execute outside a database transaction");
        }
    }

    private static void validateInput(
            DocumentReadService.Download original) {

        if (original.size() > MAX_INPUT_BYTES) {

            throw new ProcessingFailure(
                    Code.INPUT_LIMIT_EXCEEDED,
                    "Document exceeds extraction input limit");
        }
    }


    private Extraction extractOriginal(
            UUID documentId,
            DocumentReadService.Download original) {


        requireNoActiveTransaction();

        Path temporary = null;

        try {

            try {
                temporary = Files.createTempFile(
                        "docgrid-extraction-", ".pdf");
            } catch (IOException failure) {
                throw unavailable(failure);
            }

            copyOriginal(original, temporary);

            var result = processor.process(temporary, limits);

            return new Extraction(
                    documentId,
                    result.outcome(),
                    result.text());

        } catch (DocumentProcessor.PolicyExceeded failure) {

            throw new ProcessingFailure(
                    Code.PROCESSING_LIMIT_EXCEEDED,
                    failure.getMessage(),
                    failure);

        } catch (DocumentProcessor.InvalidPdf failure) {

            throw new ProcessingFailure(
                    Code.INVALID_PDF,
                    "Document could not be processed",
                    failure);

        } catch (FileSystemException failure) {

            throw unavailable(failure);

        } catch (IOException failure) {

            throw new ProcessingFailure(
                    Code.PROCESSING_IO_FAILURE,
                    "Document could not be processed",
                    failure);

        } finally {

            try {

                if (temporary != null) {
                    Files.deleteIfExists(temporary);
                }

            } catch (IOException failure) {

                log.warn("Extraction temporary file cleanup failed");

            }
        }
    }

    private static void copyOriginal(
            DocumentReadService.Download original,
            Path target) {

        try (var input = original.content().openStream();
             var output = Files.newOutputStream(target)) {

            var digest = sha256Digest();
            byte[] buffer = new byte[64 * 1024];
            long copied = 0;
            int read;

            while ((read = input.read(buffer)) != -1) {

                copied += read;

                if (copied > original.size()) {
                    throw new IOException(
                            "Original size changed during extraction");
                }

                digest.update(buffer, 0, read);
                output.write(buffer, 0, read);
            }

            if (copied != original.size()) {
                throw new IOException(
                        "Original size does not match metadata");
            }
            String actual = java.util.HexFormat.of().formatHex(digest.digest());
            if (!actual.equals(original.sha256())) {
                throw new ProcessingFailure(Code.CONTENT_INTEGRITY_FAILURE, "Document content failed integrity verification");
            }

        } catch (IOException failure) {
            throw unavailable(failure);
        }
    }

    private static java.security.MessageDigest sha256Digest() {
        try {
            return java.security.MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException failure) {
            throw new IllegalStateException("Required SHA-256 algorithm unavailable", failure);
        }
    }

    private static ProcessingFailure unavailable(IOException cause) {

        return new ProcessingFailure(
                Code.STORAGE_UNAVAILABLE,
                "Document content is unavailable",
                cause);
    }


}
