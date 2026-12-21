package com.codeforgelabs.docgrid;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.codeforgelabs.docgrid.document.application.DocumentExtractionService;
import com.codeforgelabs.docgrid.document.application.DocumentReadService;
import com.codeforgelabs.docgrid.processing.DocumentProcessor;
import com.codeforgelabs.docgrid.processing.ExtractionCapacity;
import com.codeforgelabs.docgrid.processing.ProcessingFailure;
import com.codeforgelabs.docgrid.processing.ProcessingFailure.Code;

import java.io.IOException;
import java.io.ByteArrayInputStream;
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
                new ExtractionCapacity(1));

        try (var executor = Executors.newSingleThreadExecutor()) {

            var running = executor.submit(() ->
                    service.extract("owner", id));

            try {

                assertThat(entered.await(5, TimeUnit.SECONDS))
                        .isTrue();

                assertThat(temporary.get()).exists();

                expectFailure(
                        () -> service.extract("owner", id),
                        Code.CAPACITY_UNAVAILABLE);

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
                new ExtractionCapacity(1));

        expectFailure(() -> service.extract("owner", id),
                Code.PROCESSING_LIMIT_EXCEEDED);

        assertThat(temporary.get()).doesNotExist();

        var retry = service.extract("owner", id);

        assertThat(retry.outcome())
                .isEqualTo(DocumentProcessor.Outcome.EXTRACTED);

        assertThat(calls.get()).isEqualTo(2);

        assertThat(temporary.get()).doesNotExist();
    }

    @Test
    void reservedCapacityBlocksSynchronousExtraction() {

        UUID id = UUID.randomUUID();

        var capacity = new ExtractionCapacity(1);
        var documents = mock(DocumentReadService.class);

        when(documents.download("owner", id))
                .thenAnswer(invocation -> original());

        var calls = new AtomicInteger();

        var service = new DocumentExtractionService(
                documents,
                (file, limits) -> {
                    calls.incrementAndGet();
                    return result();
                },
                100, 1024, 30, capacity);

        try (var reservation =
                     capacity.tryReserve().orElseThrow()) {

            expectFailure(() -> service.extract("owner", id),
                    Code.CAPACITY_UNAVAILABLE);

            assertThat(calls.get()).isZero();
            assertThat(capacity.availablePermits()).isZero();
        }

        assertThat(service.extract("owner", id).outcome())
                .isEqualTo(DocumentProcessor.Outcome.EXTRACTED);

        assertThat(calls.get()).isEqualTo(1);
        assertThat(capacity.availablePermits()).isEqualTo(1);
    }

    @Test
    @Timeout(20)
    void synchronousExecutionBlocksBackgroundReservation()
            throws Exception {

        UUID id = UUID.randomUUID();

        var capacity = new ExtractionCapacity(1);
        var documents = mock(DocumentReadService.class);

        when(documents.download("owner", id))
                .thenAnswer(invocation -> original());

        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);

        var service = new DocumentExtractionService(
                documents,
                (file, limits) -> {

                    entered.countDown();

                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) {
                            throw new IOException("Fixture timeout");
                        }
                    } catch (InterruptedException failure) {
                        Thread.currentThread().interrupt();
                        throw new IOException(failure);
                    }

                    return result();
                },
                100, 1024, 30, capacity);

        try (var executor = Executors.newSingleThreadExecutor()) {

            var running = executor.submit(() ->
                    service.extract("owner", id));

            try {

                assertThat(entered.await(5, TimeUnit.SECONDS))
                        .isTrue();

                assertThat(capacity.tryReserve()).isEmpty();
                assertThat(capacity.availablePermits()).isZero();

            } finally {
                release.countDown();
            }

            assertThat(running.get(5, TimeUnit.SECONDS).outcome())
                    .isEqualTo(DocumentProcessor.Outcome.EXTRACTED);
        }

        assertThat(capacity.availablePermits()).isEqualTo(1);
    }

    @Test
    void reservedExecutionDoesNotAcquireSecondPermit() {

        UUID document = UUID.randomUUID();
        UUID version = UUID.randomUUID();
        UUID workspace = UUID.randomUUID();
        UUID owner = UUID.randomUUID();

        var capacity = new ExtractionCapacity(1);
        var documents = mock(DocumentReadService.class);

        when(documents.downloadVersion(
                document, version, workspace, owner))
                .thenAnswer(invocation -> original());

        var calls = new AtomicInteger();

        var service = new DocumentExtractionService(
                documents,
                (file, limits) -> {

                    assertThat(capacity.availablePermits()).isZero();

                    calls.incrementAndGet();

                    return result();
                },
                100, 1024, 30, capacity);

        try (var reservation =
                     capacity.tryReserve().orElseThrow()) {

            var extraction = service.extractReservedVersion(
                    document, version, workspace, owner, reservation);

            assertThat(extraction.outcome())
                    .isEqualTo(DocumentProcessor.Outcome.EXTRACTED);

            assertThat(extraction.documentId()).isEqualTo(document);

            assertThat(calls.get()).isEqualTo(1);

            assertThat(capacity.availablePermits()).isEqualTo(1);

            assertThatThrownBy(() ->
                    service.extractReservedVersion(
                            document, version, workspace,
                            owner, reservation))
                    .isInstanceOf(IllegalStateException.class);
        }

        assertThat(capacity.availablePermits()).isEqualTo(1);
    }

    @Test
    void reservedProcessingFailureRestoresCapacityAndDeletesInput() {

        UUID document = UUID.randomUUID();
        UUID version = UUID.randomUUID();
        UUID workspace = UUID.randomUUID();
        UUID owner = UUID.randomUUID();

        var capacity = new ExtractionCapacity(1);
        var documents = mock(DocumentReadService.class);

        when(documents.downloadVersion(
                document, version, workspace, owner))
                .thenAnswer(invocation -> original());

        var temporary = new AtomicReference<Path>();

        var service = new DocumentExtractionService(
                documents,
                (file, limits) -> {

                    temporary.set(file);

                    throw new DocumentProcessor.PolicyExceeded(
                            "Injected policy failure");
                },
                100, 1024, 30, capacity);

        try (var reservation =
                     capacity.tryReserve().orElseThrow()) {

            expectFailure(() ->
                    service.extractReservedVersion(
                            document, version, workspace,
                            owner, reservation),
                    Code.PROCESSING_LIMIT_EXCEEDED);

            assertThat(temporary.get()).isNotNull();
            assertThat(temporary.get()).doesNotExist();

            assertThat(capacity.availablePermits()).isEqualTo(1);
        }

        assertThat(capacity.availablePermits()).isEqualTo(1);
    }

    @Test
    void reservedVersionLookupFailureRestoresCapacity() {

        UUID document = UUID.randomUUID();
        UUID version = UUID.randomUUID();
        UUID workspace = UUID.randomUUID();
        UUID owner = UUID.randomUUID();

        var capacity = new ExtractionCapacity(1);
        var documents = mock(DocumentReadService.class);

        when(documents.downloadVersion(
                document, version, workspace, owner))
                .thenThrow(new ProcessingFailure(
                        Code.VERSION_NOT_FOUND, "Document version not found"));

        var service = new DocumentExtractionService(
                documents,
                (file, limits) -> {
                    throw new AssertionError(
                            "Processor must not execute");
                },
                100, 1024, 30, capacity);

        try (var reservation =
                     capacity.tryReserve().orElseThrow()) {

            expectFailure(() ->
                    service.extractReservedVersion(
                            document, version, workspace,
                            owner, reservation),
                    Code.VERSION_NOT_FOUND);

            assertThat(capacity.availablePermits()).isEqualTo(1);
        }
    }

    @Test
    void rejectsForeignCapacityReservation() {

        UUID id = UUID.randomUUID();

        var capacity = new ExtractionCapacity(1);
        var foreign = new ExtractionCapacity(1);

        var documents = mock(DocumentReadService.class);

        var service = new DocumentExtractionService(
                documents,
                (file, limits) -> {
                    throw new AssertionError(
                            "Processor must not execute");
                },
                100, 1024, 30, capacity);

        try (var reservation =
                     foreign.tryReserve().orElseThrow()) {

            assertThatThrownBy(() ->
                    service.extractReservedVersion(
                            id, id, id, id, reservation))
                    .isInstanceOf(IllegalArgumentException.class);

            assertThat(capacity.availablePermits()).isEqualTo(1);
            assertThat(foreign.availablePermits()).isZero();

            org.mockito.Mockito.verifyNoInteractions(documents);
        }

        assertThat(foreign.availablePermits()).isEqualTo(1);
    }

    @Test
    void rejectsExtractionInsideActiveTransaction() {

        UUID id = UUID.randomUUID();

        var capacity = new ExtractionCapacity(1);
        var documents = mock(DocumentReadService.class);

        var service = new DocumentExtractionService(
                documents,
                (file, limits) -> {
                    throw new AssertionError(
                            "Processor must not execute");
                },
                100, 1024, 30, capacity);

        boolean previous =
                org.springframework.transaction.support
                        .TransactionSynchronizationManager
                        .isActualTransactionActive();

        try {

            org.springframework.transaction.support
                    .TransactionSynchronizationManager
                    .setActualTransactionActive(true);

            assertThatThrownBy(() ->
                    service.extract("owner", id))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("outside a database transaction");

            assertThatThrownBy(() ->
                    service.extractVersion(id, id, id, id))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("outside a database transaction");

            try (var reservation =
                         capacity.tryReserve().orElseThrow()) {

                assertThatThrownBy(() ->
                        service.extractReservedVersion(
                                id, id, id, id, reservation))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining(
                                "outside a database transaction");

                assertThat(capacity.availablePermits()).isEqualTo(1);
            }

            org.mockito.Mockito.verifyNoInteractions(documents);

        } finally {

            org.springframework.transaction.support
                    .TransactionSynchronizationManager
                    .setActualTransactionActive(previous);
        }

        assertThat(capacity.availablePermits()).isEqualTo(1);
    }

    private static DocumentReadService.Download original() {

        byte[] bytes = {1, 2, 3};

        return new DocumentReadService.Download(
                () -> new ByteArrayInputStream(bytes), bytes.length, "039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81");
    }

    private static DocumentProcessor.Result result() {

        return new DocumentProcessor.Result(
                DocumentProcessor.Outcome.EXTRACTED,
                "Fixture result");
    }

    private static void expectFailure(
            Runnable action, Code expected) {

        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(
                        ProcessingFailure.class,
                        failure -> assertThat(
                                failure.code())
                                .isEqualTo(expected));
    }
}
