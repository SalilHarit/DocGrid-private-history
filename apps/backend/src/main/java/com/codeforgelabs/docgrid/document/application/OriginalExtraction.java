package com.codeforgelabs.docgrid.document.application;
import com.codeforgelabs.docgrid.processing.DocumentProcessor;
import com.codeforgelabs.docgrid.processing.ProcessingFailure;
import com.codeforgelabs.docgrid.processing.ProcessingFailure.Code;
import com.codeforgelabs.docgrid.storage.OriginalContent;
import java.io.IOException;
import java.nio.file.*;
import java.util.UUID;
import org.slf4j.LoggerFactory;
public final class OriginalExtraction {
    private static final org.slf4j.Logger log = LoggerFactory.getLogger(OriginalExtraction.class);
    private final DocumentProcessor processor;
    private final DocumentProcessor.Limits limits;
    public OriginalExtraction(DocumentProcessor processor, DocumentProcessor.Limits limits) {
        this.processor = processor; this.limits = limits;
    }
    public record Original(OriginalContent content, long size, String sha256) {}
    public Extraction extractOriginal(
            UUID documentId,
            Original original) {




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
            Original original,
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