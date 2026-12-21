package com.codeforgelabs.docgrid;

import com.codeforgelabs.docgrid.storage.LocalUploadStorage;
import com.codeforgelabs.docgrid.document.application.DocumentReadService;
import com.codeforgelabs.docgrid.document.application.DocumentExtractionService;
import com.codeforgelabs.docgrid.processing.DocumentProcessor;
import com.codeforgelabs.docgrid.processing.ExtractionCapacity;
import com.codeforgelabs.docgrid.processing.ProcessingFailure;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OriginalContentTests {

    @TempDir
    Path root;

    @Test
    void opensOriginalBytes() throws IOException {

        UUID id = UUID.randomUUID();
        byte[] bytes = {1, 2, 3};

        createOriginal(id, bytes);

        var storage = new LocalUploadStorage(root.toString());

        var content = storage.original(
                id, key(id), bytes.length);

        try (var input = content.openStream()) {
            assertThat(input.readAllBytes()).isEqualTo(bytes);
        }
    }

    @Test
    void rejectsMismatchedObjectIdentity() throws IOException {

        UUID id = UUID.randomUUID();

        createOriginal(id, new byte[] {1, 2, 3});

        var storage = new LocalUploadStorage(root.toString());

        assertThatThrownBy(() ->
                storage.original(
                        id, key(UUID.randomUUID()), 3))
                .isInstanceOf(IOException.class);
    }

    @Test
    void revalidatesOriginalWhenStreamIsOpened()
            throws IOException {

        UUID id = UUID.randomUUID();

        Path original = createOriginal(
                id, new byte[] {1, 2, 3});

        var storage = new LocalUploadStorage(root.toString());

        var content = storage.original(id, key(id), 3);

        Files.write(original, new byte[] {1});

        assertThatThrownBy(() -> {
            try (var input = content.openStream()) {
                input.read();
            }
        }).isInstanceOf(IOException.class);
    }

    @Test
    void extractionClosesStreamBeforeProcessing() {

        UUID id = UUID.randomUUID();

        var opened = new AtomicInteger();
        var closed = new AtomicInteger();

        var documents = mock(DocumentReadService.class);

        when(documents.download("owner", id))
                .thenReturn(new DocumentReadService.Download(
                        () -> {
                            opened.incrementAndGet();

                            return new ByteArrayInputStream(
                                    new byte[] {1, 2, 3}) {

                                @Override
                                public void close() {
                                    closed.incrementAndGet();
                                }
                            };
                        }, 3));

        var capacity = new ExtractionCapacity(1);

        var service = new DocumentExtractionService(
                documents,
                (file, limits) -> {

                    assertThat(opened.get()).isEqualTo(1);
                    assertThat(closed.get()).isEqualTo(1);

                    assertThat(Files.readAllBytes(file))
                            .containsExactly(
                                    (byte) 1, (byte) 2, (byte) 3);

                    return new DocumentProcessor.Result(
                            DocumentProcessor.Outcome.EXTRACTED,
                            "fixture");
                },
                100, 1024, 30, capacity);

        assertThat(opened.get()).isZero();

        service.extract("owner", id);

        assertThat(closed.get()).isEqualTo(1);
        assertThat(capacity.availablePermits()).isEqualTo(1);
    }

    @Test
    void readFailureClosesStreamAndRestoresCapacity() {

        UUID id = UUID.randomUUID();

        var closed = new AtomicInteger();
        var documents = mock(DocumentReadService.class);

        when(documents.download("owner", id))
                .thenReturn(new DocumentReadService.Download(
                        () -> new InputStream() {

                            @Override
                            public int read() throws IOException {
                                throw new IOException(
                                        "Injected read failure");
                            }

                            @Override
                            public void close() {
                                closed.incrementAndGet();
                            }
                        }, 3));

        var capacity = new ExtractionCapacity(1);

        var service = new DocumentExtractionService(
                documents,
                (file, limits) -> {
                    throw new AssertionError(
                            "Processor must not execute");
                },
                100, 1024, 30, capacity);

        assertThatThrownBy(() -> service.extract("owner", id))
                .isInstanceOfSatisfying(
                        ProcessingFailure.class,
                        failure -> assertThat(failure.code())
                                .isEqualTo(
                                        ProcessingFailure.Code
                                                .STORAGE_UNAVAILABLE));

        assertThat(closed.get()).isEqualTo(1);
        assertThat(capacity.availablePermits()).isEqualTo(1);
    }

    private Path createOriginal(UUID id, byte[] bytes)
            throws IOException {

        Path directory = Files.createDirectory(
                root.resolve(id.toString()));

        return Files.write(
                directory.resolve("original.pdf"), bytes);
    }

    private static String key(UUID id) {
        return id + "/original.pdf";
    }
}
