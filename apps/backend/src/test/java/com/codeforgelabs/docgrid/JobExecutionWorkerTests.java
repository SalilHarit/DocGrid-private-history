package com.codeforgelabs.docgrid;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.codeforgelabs.docgrid.document.application.DocumentExtractionService;
import com.codeforgelabs.docgrid.document.application.Extraction;
import com.codeforgelabs.docgrid.job.application.JobExecutionWorker;
import com.codeforgelabs.docgrid.job.application.JobExecutionWorker.ExecutionOutcome;
import com.codeforgelabs.docgrid.job.infrastructure.JobLifecycleRepository;
import com.codeforgelabs.docgrid.job.application.JobClaim;
import com.codeforgelabs.docgrid.processing.DocumentProcessor.Outcome;
import com.codeforgelabs.docgrid.processing.ExtractionCapacity;
import com.codeforgelabs.docgrid.processing.ProcessingFailure;
import com.codeforgelabs.docgrid.processing.ProcessingFailure.Code;
import com.codeforgelabs.docgrid.storage.LocalJobResultStorage;
import com.codeforgelabs.docgrid.storage.JobResultStorage;
import com.codeforgelabs.docgrid.storage.PublishedResult;
import com.codeforgelabs.docgrid.storage.ResultContent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import tools.jackson.databind.json.JsonMapper;

class JobExecutionWorkerTests {

    private final JobLifecycleRepository repository =
            mock(JobLifecycleRepository.class);

    private final DocumentExtractionService extraction =
            mock(DocumentExtractionService.class);

    private final JobResultStorage storage =
            mock(JobResultStorage.class);

    private final ExtractionCapacity capacity =
            new ExtractionCapacity(1);

    private final JobClaim claim = new JobClaim(
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            "EXTRACT_TEXT",
            "native-pdf-v1",
            1,
            UUID.randomUUID(),
            OffsetDateTime.now().plusSeconds(60));

    private final Extraction result = new Extraction(
            claim.documentId(),
            Outcome.EXTRACTED,
            "Worker fixture");

    private final ResultContent publishedContent =
            new ResultContent(
                    result.documentId(),
                    result.outcome().name(),
                    result.text());

    private final String key =
            LocalJobResultStorage.keyFor(
                    claim.jobId(), claim.leaseToken());

    private final PublishedResult descriptor =
            new PublishedResult(key, 100, "a".repeat(64));

    private final JobExecutionWorker worker =
            new JobExecutionWorker(
                    repository, extraction, storage);

    @TempDir
    Path temp;

    @AfterEach
    void capacityIsAlwaysRestored() {

        assertThat(capacity.availablePermits())
                .isEqualTo(1);
    }

    @Test
    void completesOnlyAfterPublication() throws Exception {

        liveLease();
        successfulExtraction();
        successfulPublication();

        when(repository.complete(
                claim.jobId(), claim.leaseToken(), descriptor))
                .thenReturn(true);

        assertThat(run()).isEqualTo(
                ExecutionOutcome.SUCCEEDED);

        var order = inOrder(
                repository, extraction, storage);

        order.verify(repository).heartbeat(
                claim.jobId(), claim.leaseToken());

        order.verify(extraction).extractReservedVersion(
                eq(claim.documentId()),
                eq(claim.versionId()),
                eq(claim.workspaceId()),
                eq(claim.ownerId()),
                any());

        order.verify(repository).heartbeat(
                claim.jobId(), claim.leaseToken());

        order.verify(storage).publish(
                claim.jobId(), claim.leaseToken(), publishedContent);

        order.verify(repository).complete(
                claim.jobId(), claim.leaseToken(), descriptor);

        order.verifyNoMoreInteractions();
    }

    @Test
    void recordsPermanentProcessingFailure() {

        verifyProcessingFailure(
                Code.INVALID_PDF,
                "INVALID_PDF",
                false);
    }

    @Test
    void recordsRetryableProcessingFailure() {

        verifyProcessingFailure(
                Code.STORAGE_UNAVAILABLE,
                "STORAGE_UNAVAILABLE",
                true);
    }

    @Test
    void admissionRejectionAfterClaimIsInternalError() {

        verifyProcessingFailure(
                Code.CAPACITY_UNAVAILABLE,
                "INTERNAL_ERROR",
                true);
    }

    @Test
    void acknowledgesCancellationBeforeExtraction() {

        when(repository.acknowledgeCancellation(
                claim.jobId(), claim.leaseToken()))
                .thenReturn(true);

        assertThat(run()).isEqualTo(
                ExecutionOutcome.CANCELLED);

        verifyNoInteractions(extraction, storage);

        verify(repository, never()).complete(
                any(), any(), any(PublishedResult.class));
    }

    @Test
    void expiredClaimDoesNotBeginExtraction() {

        assertThat(run()).isEqualTo(
                ExecutionOutcome.LEASE_LOST);

        verifyNoInteractions(extraction, storage);

        verify(repository, never()).complete(
                any(), any(), any(PublishedResult.class));
    }

    @Test
    void cancellationDuringExtractionPreventsPublication() {

        when(repository.heartbeat(
                claim.jobId(), claim.leaseToken()))
                .thenReturn(true, false);

        successfulExtraction();

        when(repository.acknowledgeCancellation(
                claim.jobId(), claim.leaseToken()))
                .thenReturn(true);

        assertThat(run()).isEqualTo(
                ExecutionOutcome.CANCELLED);

        verifyNoInteractions(storage);

        verify(repository, never()).complete(
                any(), any(), any(PublishedResult.class));
    }

    @Test
    void publicationFailureRecordsRetryableFailure()
            throws Exception {

        liveLease();
        successfulExtraction();

        when(storage.publish(
                claim.jobId(), claim.leaseToken(), publishedContent))
                .thenThrow(new IOException("Injected IO failure"));

        when(repository.fail(
                claim.jobId(),
                claim.leaseToken(),
                "RESULT_STORAGE_UNAVAILABLE",
                true))
                .thenReturn(true);

        assertThat(run()).isEqualTo(
                ExecutionOutcome.FAILURE_RECORDED);

        verify(repository).fail(
                claim.jobId(),
                claim.leaseToken(),
                "RESULT_STORAGE_UNAVAILABLE",
                true);

        verify(repository, never()).complete(
                any(), any(), any(PublishedResult.class));
    }

    @Test
    void foreignPublicationCannotReachCompletion() throws Exception {
        liveLease();
        successfulExtraction();

        when(storage.publish(
                claim.jobId(), claim.leaseToken(), publishedContent))
                .thenReturn(new PublishedResult(
                        PublishedResult.keyFor(claim.jobId(), UUID.randomUUID()),
                        100, "a".repeat(64)));
        when(repository.fail(
                claim.jobId(), claim.leaseToken(), "INTERNAL_ERROR", true))
                .thenReturn(true);

        assertThat(run()).isEqualTo(ExecutionOutcome.FAILURE_RECORDED);
        verify(repository, never()).complete(
                any(), any(), any(PublishedResult.class));
        verify(repository).fail(
                claim.jobId(), claim.leaseToken(), "INTERNAL_ERROR", true);
    }

    @Test
    void rejectedCompletionDoesNotReportSuccess()
            throws Exception {

        liveLease();
        successfulExtraction();
        successfulPublication();

        assertThat(run()).isEqualTo(
                ExecutionOutcome.LEASE_LOST);

        verify(repository).complete(
                claim.jobId(), claim.leaseToken(), descriptor);

        verify(repository, never()).fail(
                any(), any(), anyString(), anyBoolean());
    }

    @Test
    void ambiguousCompletionPreservesPublishedResult()
            throws Exception {

        liveLease();
        successfulExtraction();

        var realStorage = new LocalJobResultStorage(
                temp.toString(),
                JsonMapper.builder().build());

        var realWorker = new JobExecutionWorker(
                repository, extraction, realStorage);

        when(repository.complete(
                eq(claim.jobId()), eq(claim.leaseToken()),
                any(PublishedResult.class)))
                .thenThrow(
                        new DataAccessResourceFailureException(
                                "Injected lost commit acknowledgement"));

        var reservation =
                capacity.tryReserve().orElseThrow();

        assertThat(realWorker.execute(claim, reservation))
                .isEqualTo(
                        ExecutionOutcome.STATE_UNCONFIRMED);

        Path published = temp.resolve(key);

        assertThat(published).isRegularFile();

        byte[] bytes = Files.readAllBytes(published);
        var captured = org.mockito.ArgumentCaptor.forClass(PublishedResult.class);
        verify(repository).complete(
                eq(claim.jobId()), eq(claim.leaseToken()), captured.capture());
        assertThat(captured.getValue().key()).isEqualTo(key);
        assertThat(captured.getValue().sizeBytes()).isEqualTo(bytes.length);
        assertThat(captured.getValue().sha256()).isEqualTo(
                java.util.HexFormat.of().formatHex(
                        java.security.MessageDigest.getInstance("SHA-256")
                                .digest(bytes)));

        var envelope = JsonMapper.builder().build()
                .readValue(
                        bytes,
                        LocalJobResultStorage.ResultEnvelope.class);

        assertThat(envelope.text())
                .isEqualTo(result.text());

        assertThat(envelope.leaseToken())
                .isEqualTo(claim.leaseToken());

        verify(repository, never()).fail(
                any(), any(), anyString(), anyBoolean());

        verify(repository, never())
                .acknowledgeCancellation(any(), any());
    }

    @Test
    void heartbeatFailureReleasesReservation() {

        var cause = new DataAccessResourceFailureException(
                "Injected heartbeat failure");

        when(repository.heartbeat(
                claim.jobId(), claim.leaseToken()))
                .thenThrow(cause);

        assertThatThrownBy(this::run)
                .isSameAs(cause);

        verifyNoInteractions(extraction, storage);
    }

    @Test
    void rejectsExecutionInsideActiveTransaction() {

        boolean previous = TransactionSynchronizationManager
                .isActualTransactionActive();

        TransactionSynchronizationManager
                .setActualTransactionActive(true);

        try {

            assertThatThrownBy(this::run)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(
                            "no active transaction");

        } finally {

            TransactionSynchronizationManager
                    .setActualTransactionActive(previous);
        }

        verifyNoInteractions(
                repository, extraction, storage);
    }

    @Test
    void cancellationWinsOverFailureRecording() {

        liveLease();

        failingExtraction(
                new ProcessingFailure(
                        Code.INVALID_PDF, "Fixture"));

        when(repository.acknowledgeCancellation(
                claim.jobId(), claim.leaseToken()))
                .thenReturn(true);

        assertThat(run()).isEqualTo(
                ExecutionOutcome.CANCELLED);

        verify(repository).fail(
                claim.jobId(),
                claim.leaseToken(),
                "INVALID_PDF",
                false);

        verifyNoInteractions(storage);
    }

    @Test
    void failureRecordingExceptionLeavesStateUnconfirmed() {

        liveLease();

        failingExtraction(
                new ProcessingFailure(
                        Code.INVALID_PDF, "Fixture"));

        when(repository.fail(
                claim.jobId(),
                claim.leaseToken(),
                "INVALID_PDF",
                false))
                .thenThrow(
                        new DataAccessResourceFailureException(
                                "Injected failure recording error"));

        assertThat(run()).isEqualTo(
                ExecutionOutcome.STATE_UNCONFIRMED);

        verifyNoInteractions(storage);

        verify(repository, never())
                .acknowledgeCancellation(any(), any());
    }

    private ExecutionOutcome run() {

        return worker.execute(
                claim,
                capacity.tryReserve().orElseThrow());
    }

    private void liveLease() {

        when(repository.heartbeat(
                claim.jobId(), claim.leaseToken()))
                .thenReturn(true);
    }

    private void successfulExtraction() {

        when(extraction.extractReservedVersion(
                eq(claim.documentId()),
                eq(claim.versionId()),
                eq(claim.workspaceId()),
                eq(claim.ownerId()),
                any()))
                .thenAnswer(invocation -> {

                    ExtractionCapacity.Reservation reservation =
                            invocation.getArgument(4);

                    return reservation.execute(
                            capacity, () -> result);
                });
    }

    private void failingExtraction(
            RuntimeException failure) {

        when(extraction.extractReservedVersion(
                eq(claim.documentId()),
                eq(claim.versionId()),
                eq(claim.workspaceId()),
                eq(claim.ownerId()),
                any()))
                .thenAnswer(invocation -> {

                    ExtractionCapacity.Reservation reservation =
                            invocation.getArgument(4);

                    return reservation.execute(
                            capacity,
                            () -> { throw failure; });
                });
    }

    private void successfulPublication()
            throws IOException {

        when(storage.publish(
                claim.jobId(), claim.leaseToken(), publishedContent))
                .thenReturn(descriptor);
    }

    private void verifyProcessingFailure(
            Code code,
            String expectedCode,
            boolean retryable) {

        liveLease();

        failingExtraction(
                new ProcessingFailure(code, "Fixture"));

        when(repository.fail(
                claim.jobId(),
                claim.leaseToken(),
                expectedCode,
                retryable))
                .thenReturn(true);

        assertThat(run()).isEqualTo(
                ExecutionOutcome.FAILURE_RECORDED);

        verify(repository).fail(
                claim.jobId(),
                claim.leaseToken(),
                expectedCode,
                retryable);

        verifyNoInteractions(storage);

        verify(repository, never()).complete(
                any(), any(), any(PublishedResult.class));
    }
}
