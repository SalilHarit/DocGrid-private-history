package com.codeforgelabs.docgrid.job.application;

import com.codeforgelabs.docgrid.job.infrastructure.JobLifecycleRepository;
import com.codeforgelabs.docgrid.job.infrastructure.JobLifecycleRepository.JobClaim;
import com.codeforgelabs.docgrid.processing.ExtractionCapacity;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
@Profile("dev")
public class BoundedJobExecutor implements AutoCloseable {

    private static final Logger log =
            LoggerFactory.getLogger(BoundedJobExecutor.class);

    private final JobLifecycleRepository repository;

    private final JobExecutionWorker worker;

    private final JobLeaseHeartbeat heartbeat;

    private final ExtractionCapacity extractionCapacity;

    private final Semaphore admission;

    private final ThreadPoolExecutor executor;

    private final int limit;

    private final Object lifecycle = new Object();

    private boolean accepting = true;

    public BoundedJobExecutor(
            JobLifecycleRepository repository,
            JobExecutionWorker worker,
            JobLeaseHeartbeat heartbeat,
            ExtractionCapacity extractionCapacity,
            @Value("${docgrid.jobs.workers:2}") int workers) {

        if (workers < 1) {
            throw new IllegalArgumentException(
                    "Worker count must be positive");
        }

        this.repository = Objects.requireNonNull(repository);
        this.worker = Objects.requireNonNull(worker);
        this.heartbeat = Objects.requireNonNull(heartbeat);

        this.extractionCapacity =
                Objects.requireNonNull(extractionCapacity);

        this.limit = workers;
        this.admission = new Semaphore(workers);

        AtomicInteger sequence = new AtomicInteger();

        this.executor = new ThreadPoolExecutor(
                workers,
                workers,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(workers),
                task -> {
                    Thread thread = new Thread(
                            task,
                            "docgrid-job-worker-"
                                    + sequence.incrementAndGet());

                    thread.setDaemon(false);

                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    public enum DispatchOutcome {
        SUBMITTED,
        WORKER_SATURATED,
        EXTRACTION_SATURATED,
        EMPTY,
        STOPPED,
        SUBMISSION_REJECTED
    }

    public DispatchOutcome dispatchOne(String workerId) {

        if (workerId == null || workerId.isBlank()) {
            throw new IllegalArgumentException(
                    "Worker identity is required");
        }

        if (TransactionSynchronizationManager
                .isActualTransactionActive()) {

            throw new IllegalStateException(
                    "Dispatch requires no active transaction");
        }

        synchronized (lifecycle) {

            if (!accepting) {
                return DispatchOutcome.STOPPED;
            }

            if (!admission.tryAcquire()) {
                return DispatchOutcome.WORKER_SATURATED;
            }

            ExtractionCapacity.Reservation reservation = null;

            boolean transferred = false;

            try {

                Optional<ExtractionCapacity.Reservation> reserved =
                        extractionCapacity.tryReserve();

                if (reserved.isEmpty()) {
                    return DispatchOutcome.EXTRACTION_SATURATED;
                }

                reservation = reserved.orElseThrow();

                Optional<JobClaim> candidate =
                        repository.claimNext(workerId);

                if (candidate.isEmpty()) {
                    return DispatchOutcome.EMPTY;
                }

                JobClaim claim = candidate.orElseThrow();

                ExtractionCapacity.Reservation ownedReservation =
                        reservation;

                try {

                    executor.execute(() ->
                            executeClaim(claim, ownedReservation));

                    transferred = true;

                    return DispatchOutcome.SUBMITTED;

                } catch (RejectedExecutionException rejected) {

                    recordRejectedSubmission(claim);

                    return DispatchOutcome.SUBMISSION_REJECTED;
                }

            } finally {

                if (!transferred) {

                    if (reservation != null) {
                        reservation.close();
                    }

                    admission.release();
                }
            }
        }
    }

    private void executeClaim(
            JobClaim claim,
            ExtractionCapacity.Reservation reservation) {

        try (reservation;
             var registration = heartbeat.register(claim)) {

            JobExecutionWorker.ExecutionOutcome outcome =
                    worker.execute(claim, reservation);

            log.debug(
                    "Job {} attempt {} finished with {}",
                    claim.jobId(),
                    claim.attemptNumber(),
                    outcome);

        } catch (RuntimeException failure) {

            // Do not infer database state from an exception.
            // An unconfirmed claim remains recoverable by lease expiry.
            log.error(
                    "Job {} execution state unconfirmed: {}",
                    claim.jobId(),
                    failure.getClass().getSimpleName());

        } finally {

            admission.release();
        }
    }

    private void recordRejectedSubmission(JobClaim claim) {

        try {

            boolean recorded = repository.fail(
                    claim.jobId(),
                    claim.leaseToken(),
                    "WORKER_SUBMISSION_REJECTED",
                    true);

            if (!recorded) {

                repository.acknowledgeCancellation(
                        claim.jobId(), claim.leaseToken());
            }

        } catch (RuntimeException failure) {

            log.error(
                    "Rejected submission state unconfirmed for job {}: {}",
                    claim.jobId(),
                    failure.getClass().getSimpleName());
        }
    }

    public int limit() {
        return limit;
    }

    public int availableWorkerSlots() {
        return admission.availablePermits();
    }

    public int outstandingJobs() {
        return limit - admission.availablePermits();
    }

    public int queuedTasks() {
        return executor.getQueue().size();
    }

    public boolean isTerminated() {
        return executor.isTerminated();
    }

    public boolean awaitTermination(
            long timeout,
            TimeUnit unit) throws InterruptedException {

        return executor.awaitTermination(timeout, unit);
    }

    @Override
    @PreDestroy
    public void close() {

        synchronized (lifecycle) {

            accepting = false;

            // Drain accepted work rather than silently discarding
            // tasks holding durable claims and reservations.
            executor.shutdown();
        }

        try {

            if (!executor.awaitTermination(
                    30, TimeUnit.SECONDS)) {

                log.warn(
                        "Job executor still draining after shutdown timeout");
            }

        } catch (InterruptedException interrupted) {

            Thread.currentThread().interrupt();

            log.warn(
                    "Interrupted while awaiting job executor shutdown");
        }
    }
}
