package com.codeforgelabs.docgrid;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.codeforgelabs.docgrid.document.application.UploadRecoveryCoordinator;
import com.codeforgelabs.docgrid.document.application.UploadRecoveryWorker;
import com.codeforgelabs.docgrid.document.persistence.UploadAttemptRepository;
import com.codeforgelabs.docgrid.document.persistence.UploadAttemptRepository.RecoveryCandidate;

class UploadRecoveryWorkerUnitTests {

    @Test
    void continuesAfterUnexpectedRecoveryFailure() {
        var repository = mock(UploadAttemptRepository.class);
        var coordinator = mock(UploadRecoveryCoordinator.class);

        var first = new RecoveryCandidate(
                UUID.randomUUID(),
                UUID.randomUUID(),
                "first/original.pdf");

        var second = new RecoveryCandidate(
                UUID.randomUUID(),
                UUID.randomUUID(),
                "second/original.pdf");

        when(repository.findRecoveryCandidates(25))
                .thenReturn(List.of(first, second));

        when(coordinator.recover(
                first.attemptId(),
                first.objectId(),
                first.storageKey()))
                .thenThrow(new IllegalStateException("simulated failure"));

        when(coordinator.recover(
                second.attemptId(),
                second.objectId(),
                second.storageKey()))
                .thenReturn(true);

        var worker = new UploadRecoveryWorker(repository, coordinator);

        var result = worker.runBatch();

        assertThat(result.discovered()).isEqualTo(2);
        assertThat(result.reclaimed()).isEqualTo(1);
        assertThat(result.notReclaimed()).isZero();
        assertThat(result.failed()).isEqualTo(1);

        verify(coordinator).recover(
                second.attemptId(),
                second.objectId(),
                second.storageKey());
    }
}