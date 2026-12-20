package com.codeforgelabs.docgrid.document.application;

import com.codeforgelabs.docgrid.processing.DocumentProcessor;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.FileSystemException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Semaphore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
@Profile("dev")
public class DocumentExtractionService {

    private static final Logger log =
            LoggerFactory.getLogger(DocumentExtractionService.class);

    private static final long MAX_INPUT_BYTES =
            50L * 1024 * 1024;

    private final DocumentReadService documents;
    private final DocumentProcessor processor;
    private final DocumentProcessor.Limits limits;
    private final Semaphore extractionSlots;

    public DocumentExtractionService(
            DocumentReadService documents,
            DocumentProcessor processor,
            @Value("${docgrid.extraction.max-pages:100}")
            int maxPages,
            @Value("${docgrid.extraction.max-text-bytes:1048576}")
            int maxTextBytes,
            @Value("${docgrid.extraction.timeout-seconds:30}")
            long timeoutSeconds,
            @Value("${docgrid.extraction.slots:2}")
            int slots) {

        if (slots < 1) {
            throw new IllegalArgumentException(
                    "Extraction slots must be positive");
        }

        this.documents = documents;
        this.processor = processor;

        this.limits = new DocumentProcessor.Limits(
                maxPages,
                maxTextBytes,
                Duration.ofSeconds(timeoutSeconds));

        this.extractionSlots = new Semaphore(slots);
    }

    public Extraction extract(String username, UUID documentId) {

        // Resolve ownership and original availability first.
        var original = documents.download(username, documentId);

        if (original.size() > MAX_INPUT_BYTES) {

            throw new ResponseStatusException(
                    HttpStatus.UNPROCESSABLE_CONTENT,
                    "Document exceeds extraction input limit");
        }

        // Reject excess concurrent processing without queueing.
        if (!extractionSlots.tryAcquire()) {

            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "Extraction capacity is temporarily unavailable");
        }

        Path temporary = null;

        try {

            try {
                temporary = Files.createTempFile(
                        "docgrid-extraction-", ".pdf");
            } catch (IOException failure) {
                throw unavailable();
            }

            copyOriginal(original, temporary);

            var result = processor.process(temporary, limits);

            return new Extraction(
                    documentId,
                    result.outcome(),
                    result.text());

        } catch (DocumentProcessor.PolicyExceeded failure) {

            throw new ResponseStatusException(
                    HttpStatus.UNPROCESSABLE_CONTENT,
                    failure.getMessage());

        } catch (FileSystemException failure) {

            throw unavailable();

        } catch (IOException failure) {

            throw new ResponseStatusException(
                    HttpStatus.UNPROCESSABLE_CONTENT,
                    "Document could not be processed");

        } finally {

            try {

                if (temporary != null) {
                    Files.deleteIfExists(temporary);
                }

            } catch (IOException failure) {

                log.warn("Extraction temporary file cleanup failed");

            } finally {

                extractionSlots.release();
            }
        }
    }

    private static void copyOriginal(
            DocumentReadService.Download original,
            Path target) {

        try (var input = original.content().getInputStream();
             var output = Files.newOutputStream(target)) {

            byte[] buffer = new byte[64 * 1024];
            long copied = 0;
            int read;

            while ((read = input.read(buffer)) != -1) {

                copied += read;

                if (copied > original.size()) {
                    throw new IOException(
                            "Original size changed during extraction");
                }

                output.write(buffer, 0, read);
            }

            if (copied != original.size()) {
                throw new IOException(
                        "Original size does not match metadata");
            }

        } catch (IOException failure) {
            throw unavailable();
        }
    }

    private static ResponseStatusException unavailable() {

        return new ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE,
                "Document content is unavailable");
    }

    public record Extraction(
            UUID documentId,
            DocumentProcessor.Outcome outcome,
            String text) {}
}
