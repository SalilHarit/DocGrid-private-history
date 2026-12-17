package com.codeforgelabs.docgrid.document.application;

import com.codeforgelabs.docgrid.processing.DocumentTextProcessor;
import com.codeforgelabs.docgrid.processing.DocumentTextProcessor.LimitExceeded;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
@Profile("dev")
public class DocumentExtractionService {
    private final DocumentReadService documents;
    private final DocumentTextProcessor processor;
    private final long timeoutMs;
    private final ThreadPoolExecutor workers;

    public DocumentExtractionService(DocumentReadService documents, DocumentTextProcessor processor,
            @Value("${docgrid.extraction.timeout-ms}") long timeoutMs) {
        if (timeoutMs < 1 || timeoutMs > 30_000) {
            throw new IllegalArgumentException("Extraction timeout must be within 30 seconds");
        }
        this.documents = documents;
        this.processor = processor;
        this.timeoutMs = timeoutMs;
        workers = new ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS, new SynchronousQueue<>(),
                Thread.ofPlatform().daemon(true).name("docgrid-extract-", 1).factory());
    }

    public Extraction extract(String username, UUID documentId) {
        Path original = documents.originalPath(username, documentId);
        Future<String> work;
        try {
            work = workers.submit(() -> processor.extract(original));
        } catch (RejectedExecutionException failure) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "PDF extraction is busy");
        }

        try {
            String text = work.get(timeoutMs, TimeUnit.MILLISECONDS);
            return text.isBlank()
                    ? new Extraction(documentId, Outcome.OCR_REQUIRED, "")
                    : new Extraction(documentId, Outcome.EXTRACTED, text);
        } catch (TimeoutException failure) {
            work.cancel(true);
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "PDF exceeds the extraction time limit");
        } catch (InterruptedException failure) {
            work.cancel(true);
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "PDF extraction was interrupted");
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof LimitExceeded limit) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, limit.getMessage());
            }
            if (failure.getCause() instanceof IOException) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "PDF could not be read for extraction");
            }
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "PDF extraction could not complete", failure);
        }
    }

    @PreDestroy
    public void stop() {
        workers.shutdownNow();
    }

    public enum Outcome { EXTRACTED, OCR_REQUIRED }

    public record Extraction(UUID documentId, Outcome outcome, String text) {}
}
