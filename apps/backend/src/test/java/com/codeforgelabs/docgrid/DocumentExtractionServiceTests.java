package com.codeforgelabs.docgrid;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.codeforgelabs.docgrid.document.application.DocumentExtractionService;
import com.codeforgelabs.docgrid.document.application.DocumentReadService;
import com.codeforgelabs.docgrid.processing.DocumentProcessor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.web.server.ResponseStatusException;

class DocumentExtractionServiceTests {

    @Test
    @Timeout(20)
    void rejectsSaturationAndReleasesSlotAfterCompletion()
            throws Exception {

        UUID id = UUID.randomUUID();

        var documents = mock(DocumentReadService.class);

        when(documents.download("owner", id))
                .thenAnswer(invocation -> original());

        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);

        var temporary = new AtomicReference<Path>();

        DocumentProcessor processor = (file, limits) -> {

            temporary.set(file);

            entered.countDown();

            try {

                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw new IOException("Fixture wait expired");
                }

            } catch (InterruptedException failure) {

                Thread.currentThread().interrupt();
                throw new IOException(failure);
            }

            return result();
        };

        var service = new DocumentExtractionService(
                documents,
                processor,
                100,
                1024,
                30,
                1);

        try (var executor = Executors.newSingleThreadExecutor()) {

            var running = executor.submit(() ->
                    service.extract("owner", id));

            try {

                assertThat(entered.await(5, TimeUnit.SECONDS))
                        .isTrue();

                assertThat(temporary.get()).exists();

                expectStatus(
                        () -> service.extract("owner", id),
                        503);

            } finally {

                release.countDown();
            }

            assertThat(running.get(5, TimeUnit.SECONDS).outcome())
                    .isEqualTo(DocumentProcessor.Outcome.EXTRACTED);

            assertThat(temporary.get()).doesNotExist();

            var retry = service.extract("owner", id);

            assertThat(retry.outcome())
                    .isEqualTo(DocumentProcessor.Outcome.EXTRACTED);

            assertThat(temporary.get()).doesNotExist();
        }
    }

    @Test
    void releasesSlotAndDeletesTemporaryInputAfterFailure() {

        UUID id = UUID.randomUUID();

        var documents = mock(DocumentReadService.class);

        when(documents.download("owner", id))
                .thenAnswer(invocation -> original());

        var calls = new AtomicInteger();
        var temporary = new AtomicReference<Path>();

        DocumentProcessor processor = (file, limits) -> {

            temporary.set(file);

            if (calls.getAndIncrement() == 0) {

                throw new DocumentProcessor.PolicyExceeded(
                        "Fixture policy limit exceeded");
            }

            return result();
        };

        var service = new DocumentExtractionService(
                documents,
                processor,
                100,
                1024,
                30,
                1);

        expectStatus(() -> service.extract("owner", id), 422);

        assertThat(temporary.get()).doesNotExist();

        var retry = service.extract("owner", id);

        assertThat(retry.outcome())
                .isEqualTo(DocumentProcessor.Outcome.EXTRACTED);

        assertThat(calls.get()).isEqualTo(2);

        assertThat(temporary.get()).doesNotExist();
    }

    private static DocumentReadService.Download original() {

        byte[] bytes = {1, 2, 3};

        return new DocumentReadService.Download(
                new ByteArrayResource(bytes), bytes.length);
    }

    private static DocumentProcessor.Result result() {

        return new DocumentProcessor.Result(
                DocumentProcessor.Outcome.EXTRACTED,
                "Fixture result");
    }

    private static void expectStatus(
            Runnable action, int status) {

        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(
                        ResponseStatusException.class,
                        failure -> assertThat(
                                failure.getStatusCode().value())
                                .isEqualTo(status));
    }
}