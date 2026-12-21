package com.codeforgelabs.docgrid.job.application;

import com.codeforgelabs.docgrid.document.application.ReservedDocumentExtraction;
import com.codeforgelabs.docgrid.processing.ExtractionCapacity;
import com.codeforgelabs.docgrid.processing.ProcessingFailure;
import com.codeforgelabs.docgrid.storage.JobResultStorage;
import com.codeforgelabs.docgrid.storage.PublishedResult;
import com.codeforgelabs.docgrid.storage.ResultContent;

import java.io.IOException;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
@Profile("dev")
public class JobExecutionWorker {

    private static final Logger log =
            LoggerFactory.getLogger(JobExecutionWorker.class);

    private final JobCoordinationPort repository;

    private final ReservedDocumentExtraction extraction;

    private final JobResultStorage storage;

    public JobExecutionWorker(
            JobCoordinationPort repository,
            ReservedDocumentExtraction extraction,
            JobResultStorage storage) {

        this.repository = repository;
        this.extraction = extraction;
        this.storage = storage;
    }

    public enum ExecutionOutcome {
        SUCCEEDED,
        FAILURE_RECORDED,
        CANCELLED,
        LEASE_LOST,
        STATE_UNCONFIRMED
    }

    /**
     * Executes a previously committed job claim.
     *
     * The reservation must originate from the shared
     * extraction capacity component.
     *
     * This method must not execute inside a transaction.
     */
    public ExecutionOutcome execute(
            JobClaim claim,
            ExtractionCapacity.Reservation reservation) {

        Objects.requireNonNull(reservation);

        try (reservation) {

            Objects.requireNonNull(claim);

            if (TransactionSynchronizationManager
                    .isActualTransactionActive()) {

                throw new IllegalStateException(
                        "Job execution requires no active transaction");
            }

            // Confirm ownership before expensive processing.
            // A cancelled or expired claim must not begin work.
            if (!repository.heartbeat(
                    claim.jobId(), claim.leaseToken())) {

                return acknowledgeOrLose(claim);
            }

            return process(claim, reservation);
        }
    }

    private ExecutionOutcome process(
            JobClaim claim,
            ExtractionCapacity.Reservation reservation) {

        com.codeforgelabs.docgrid.document.application.Extraction result;

        try {

            result = extraction.extractReservedVersion(
                    claim.documentId(),
                    claim.versionId(),
                    claim.workspaceId(),
                    claim.ownerId(),
                    reservation);

        } catch (ProcessingFailure failure) {

            if (failure.disposition() ==
                    ProcessingFailure.Disposition.ADMISSION_REJECTED) {

                log.error(
                        "Unexpected admission rejection for claimed job {}",
                        claim.jobId());

                return recordFailure(
                        claim, "INTERNAL_ERROR", true);
            }

            return recordFailure(
                    claim,
                    failure.code().name(),
                    failure.retryable());

        } catch (RuntimeException failure) {

            log.error(
                    "Unexpected extraction failure for job {}: {}",
                    claim.jobId(),
                    failure.getClass().getSimpleName());

            return recordFailure(
                    claim, "INTERNAL_ERROR", true);
        }

        // Extraction may have outlived its lease or received
        // a cancellation request while processing.
        if (!repository.heartbeat(
                claim.jobId(), claim.leaseToken())) {

            return acknowledgeOrLose(claim);
        }

        PublishedResult published;

        try {

            published = storage.publish(
                    claim.jobId(),
                    claim.leaseToken(),
                    new ResultContent(
                            result.documentId(),
                            result.outcome().name(),
                            result.text()));

            if (published == null || !PublishedResult.keyFor(
                    claim.jobId(), claim.leaseToken()).equals(published.key())) {
                throw new IllegalArgumentException(
                        "Published result does not belong to this attempt");
            }

        } catch (IOException failure) {

            log.warn(
                    "Result publication failed for job {}: {}",
                    claim.jobId(),
                    failure.getClass().getSimpleName());

            return recordFailure(
                    claim, "RESULT_STORAGE_UNAVAILABLE", true);

        } catch (RuntimeException failure) {

            log.error(
                    "Unexpected result publication failure for job {}: {}",
                    claim.jobId(),
                    failure.getClass().getSimpleName());

            return recordFailure(
                    claim, "INTERNAL_ERROR", true);
        }

        // Keep this boundary separate from processing failure
        // handling. A database exception may occur after commit.
        // Never delete the published artifact here.
        try {

            if (repository.complete(
                    claim.jobId(),
                    claim.leaseToken(),
                    published)) {

                return ExecutionOutcome.SUCCEEDED;
            }

        } catch (RuntimeException failure) {

            log.error(
                    "Completion state unconfirmed for job {}: {}",
                    claim.jobId(),
                    failure.getClass().getSimpleName());

            return ExecutionOutcome.STATE_UNCONFIRMED;
        }

        return acknowledgeOrLose(claim);
    }

    private ExecutionOutcome recordFailure(
            JobClaim claim,
            String errorCode,
            boolean retryable) {

        try {

            if (repository.fail(
                    claim.jobId(),
                    claim.leaseToken(),
                    errorCode,
                    retryable)) {

                return ExecutionOutcome.FAILURE_RECORDED;
            }

        } catch (RuntimeException failure) {

            log.error(
                    "Failure state unconfirmed for job {}: {}",
                    claim.jobId(),
                    failure.getClass().getSimpleName());

            return ExecutionOutcome.STATE_UNCONFIRMED;
        }

        return acknowledgeOrLose(claim);
    }

    private ExecutionOutcome acknowledgeOrLose(
            JobClaim claim) {

        try {

            if (repository.acknowledgeCancellation(
                    claim.jobId(),
                    claim.leaseToken())) {

                return ExecutionOutcome.CANCELLED;
            }

            return ExecutionOutcome.LEASE_LOST;

        } catch (RuntimeException failure) {

            log.error(
                    "Cancellation state unconfirmed for job {}: {}",
                    claim.jobId(),
                    failure.getClass().getSimpleName());

            return ExecutionOutcome.STATE_UNCONFIRMED;
        }
    }
}
