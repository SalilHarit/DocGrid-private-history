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
                        }, 3, "039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81"));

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
                        }, 3, "039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81"));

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

    @Test
    void sameSizeCorruptionMustNotReachProcessor()
            throws Exception {

        UUID id = UUID.randomUUID();

        byte[] original = new byte[3 * 64 * 1024 + 17];
        new java.util.Random(42L).nextBytes(original);

        byte[] replacement = original.clone();
        replacement[replacement.length - 1] ^= 1;

        Path path = createOriginal(id, original);

        var storage = new LocalUploadStorage(root.toString());

        var content = storage.original(
                id, key(id), original.length);

        Files.write(path, replacement);

        var documents = mock(DocumentReadService.class);

        when(documents.download("owner", id))
                .thenReturn(new DocumentReadService.Download(
                        content, original.length, java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(original))));

        var calls = new AtomicInteger();
        var capacity = new ExtractionCapacity(1);

        var service = new DocumentExtractionService(
                documents,
                (file, limits) -> {

                    calls.incrementAndGet();

                    assertThat(Files.readAllBytes(file))
                            .isEqualTo(replacement);

                    return new DocumentProcessor.Result(
                            DocumentProcessor.Outcome.EXTRACTED,
                            "corrupted fixture");
                },
                100, 1024, 30, capacity);

        Throwable failure =
                org.assertj.core.api.Assertions.catchThrowable(
                        () -> service.extract("owner", id));

        assertThat(capacity.availablePermits())
                .isEqualTo(1);

        assertThat(calls.get())
                .as("Corrupted content must not reach processor")
                .isZero();

        assertThat(failure)
                .isInstanceOfSatisfying(
                        ProcessingFailure.class,
                        integrityFailure -> {
                            assertThat(integrityFailure.code())
                                    .isEqualTo(ProcessingFailure.Code.CONTENT_INTEGRITY_FAILURE);
                            assertThat(integrityFailure.disposition())
                                    .isEqualTo(ProcessingFailure.Disposition.PERMANENT);
                            assertThat(integrityFailure.retryable())
                                    .isFalse();
                            assertThat(com.codeforgelabs.docgrid.document.api.ProcessingFailureHttpAdapter
                                    .statusFor(integrityFailure.code()).value())
                                    .isEqualTo(500);
                        });
    }

    @Test
    void corruptionRemovesExtractionTemporaryFile() throws Exception {
        UUID id = UUID.randomUUID();
        var documents = mock(DocumentReadService.class);
        var capacity = new ExtractionCapacity(1);
        // Resolve the same default temporary directory used by Files.createTempFile.
        Path probe = Files.createTempFile("docgrid-cleanup-probe-", ".tmp");
        Path directory = probe.getParent();
        Files.delete(probe);
        var before = extractionFiles(directory);
        var created = new java.util.HashSet<Path>();
        var closed = new AtomicInteger();
        when(documents.download("owner", id)).thenReturn(
                new DocumentReadService.Download(() -> {
                    created.addAll(extractionFiles(directory));
                    created.removeAll(before);
                    assertThat(created).hasSize(1);
                    return new ByteArrayInputStream(new byte[] {4, 5, 6}) {
                        @Override
                        public void close() {
                            closed.incrementAndGet();
                        }
                    };
                }, 3, "039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81"));
        var service = new DocumentExtractionService(documents,
                (file, limits) -> { throw new AssertionError("Processor must not execute"); },
                100, 1024, 30, capacity);
        assertThatThrownBy(() -> service.extract("owner", id))
                .isInstanceOfSatisfying(ProcessingFailure.class,
                        failure -> assertThat(failure.code()).isEqualTo(
                                ProcessingFailure.Code.CONTENT_INTEGRITY_FAILURE));
        assertThat(created).hasSize(1);
        for (Path file : created) {
            assertThat(Files.notExists(file)).isTrue();
        }
        assertThat(closed.get()).isEqualTo(1);
        assertThat(capacity.availablePermits()).isEqualTo(1);
    }

    private static java.util.Set<Path> extractionFiles(Path directory)
            throws IOException {
        try (var paths = Files.list(directory)) {
            return paths.filter(path -> path.getFileName().toString()
                            .startsWith("docgrid-extraction-"))
                    .filter(path -> path.getFileName().toString().endsWith(".pdf"))
                    .collect(java.util.stream.Collectors.toSet());
        }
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
