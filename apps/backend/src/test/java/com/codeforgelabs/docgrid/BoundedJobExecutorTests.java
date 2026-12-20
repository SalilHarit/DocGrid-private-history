package com.codeforgelabs.docgrid;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.codeforgelabs.docgrid.job.application.BoundedJobExecutor;
import com.codeforgelabs.docgrid.job.application.BoundedJobExecutor.DispatchOutcome;
import com.codeforgelabs.docgrid.job.application.JobExecutionWorker;
import com.codeforgelabs.docgrid.job.application.JobLeaseHeartbeat;
import com.codeforgelabs.docgrid.job.application.JobExecutionWorker.ExecutionOutcome;
import com.codeforgelabs.docgrid.job.infrastructure.JobLifecycleRepository;
import com.codeforgelabs.docgrid.job.infrastructure.JobLifecycleRepository.JobClaim;
import com.codeforgelabs.docgrid.processing.ExtractionCapacity;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Timeout(45)
class BoundedJobExecutorTests {

    private final JobLifecycleRepository repository =
            mock(JobLifecycleRepository.class);

    private final JobExecutionWorker worker =
            mock(JobExecutionWorker.class);

    private final JobLeaseHeartbeat heartbeat =
            mock(JobLeaseHeartbeat.class);

    @org.junit.jupiter.api.BeforeEach
    void configureHeartbeat() {

        lenient().when(heartbeat.register(any(JobClaim.class)))
                .thenAnswer(invocation ->
                        mock(JobLeaseHeartbeat.Registration.class));
    }

    @Test
    void rejectsInvalidWorkerCount() {

        assertThatThrownBy(() ->
                executor(new ExtractionCapacity(1), 0))
                .isInstanceOf(IllegalArgumentException.class);

        verifyNoInteractions(repository, worker);
    }

    @Test
    void emptyQueueRestoresBothReservations() {

        var capacity = new ExtractionCapacity(2);

        try (var executor = executor(capacity, 2)) {

            when(repository.claimNext("fixture"))
                    .thenReturn(Optional.empty());

            assertThat(executor.dispatchOne("fixture"))
                    .isEqualTo(DispatchOutcome.EMPTY);

            assertRestored(executor, capacity, 2, 2);

            verifyNoInteractions(worker);
        }
    }

    @Test
    void extractionSaturationPreventsClaim() {

        var capacity = new ExtractionCapacity(1);

        try (var executor = executor(capacity, 2);
             var reservation =
                     capacity.tryReserve().orElseThrow()) {

            assertThat(executor.dispatchOne("fixture"))
                    .isEqualTo(
                            DispatchOutcome.EXTRACTION_SATURATED);

            assertThat(executor.availableWorkerSlots())
                    .isEqualTo(2);

            assertThat(capacity.availablePermits())
                    .isZero();

            verifyNoInteractions(repository, worker);
        }

        assertThat(capacity.availablePermits())
                .isEqualTo(1);
    }

    @Test
    void claimFailureRestoresBothReservations() {

        var capacity = new ExtractionCapacity(2);

        var cause = new DataAccessResourceFailureException(
                "Injected claim failure");

        when(repository.claimNext("fixture"))
                .thenThrow(cause);

        try (var executor = executor(capacity, 2)) {

            assertThatThrownBy(() ->
                    executor.dispatchOne("fixture"))
                    .isSameAs(cause);

            assertRestored(executor, capacity, 2, 2);

            verifyNoInteractions(worker);
        }
    }

    @Test
    void workerSaturationPreventsAdditionalClaims()
            throws Exception {

        var capacity = new ExtractionCapacity(3);

        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);

        supplyClaims();

        when(worker.execute(any(), any()))
                .thenAnswer(invocation -> {

                    entered.countDown();

                    await(release);

                    return ExecutionOutcome.SUCCEEDED;
                });

        try (var executor = executor(capacity, 2)) {

            try {

                assertThat(executor.dispatchOne("fixture"))
                        .isEqualTo(DispatchOutcome.SUBMITTED);

                assertThat(executor.dispatchOne("fixture"))
                        .isEqualTo(DispatchOutcome.SUBMITTED);

                await(entered);

                assertThat(executor.outstandingJobs())
                        .isEqualTo(2);

                assertThat(capacity.availablePermits())
                        .isEqualTo(1);

                assertThat(executor.dispatchOne("fixture"))
                        .isEqualTo(
                                DispatchOutcome.WORKER_SATURATED);

                verify(repository, times(2))
                        .claimNext("fixture");

            } finally {
                release.countDown();
            }

            executor.close();

            assertRestored(executor, capacity, 2, 3);
        }
    }

    @Test
    void workerExceptionRestoresBothReservations()
            throws Exception {

        var capacity = new ExtractionCapacity(1);

        supplyClaims();

        when(worker.execute(any(), any()))
                .thenThrow(new IllegalStateException(
                        "Injected worker exception"));

        try (var executor = executor(capacity, 1)) {

            assertThat(executor.dispatchOne("fixture"))
                    .isEqualTo(DispatchOutcome.SUBMITTED);

            executor.close();

            assertThat(executor.isTerminated()).isTrue();

            assertRestored(executor, capacity, 1, 1);

            verify(worker).execute(any(), any());
        }
    }

    @Test
    void workerSlotRemainsOccupiedAfterExtraction()
            throws Exception {

        var capacity = new ExtractionCapacity(1);

        var publishing = new CountDownLatch(1);
        var release = new CountDownLatch(1);

        supplyClaims();

        when(worker.execute(any(), any()))
                .thenAnswer(invocation -> {

                    ExtractionCapacity.Reservation reservation =
                            invocation.getArgument(1);

                    reservation.execute(capacity, () -> "Extracted");

                    // Simulate slow result publication after the
                    // extraction permit has already been returned.
                    publishing.countDown();

                    await(release);

                    return ExecutionOutcome.SUCCEEDED;
                });

        try (var executor = executor(capacity, 1)) {

            try {

                assertThat(executor.dispatchOne("fixture"))
                        .isEqualTo(DispatchOutcome.SUBMITTED);

                await(publishing);

                assertThat(capacity.availablePermits())
                        .isEqualTo(1);

                assertThat(executor.availableWorkerSlots())
                        .isZero();

                assertThat(executor.dispatchOne("fixture"))
                        .isEqualTo(
                                DispatchOutcome.WORKER_SATURATED);

                verify(repository, times(1))
                        .claimNext("fixture");

            } finally {
                release.countDown();
            }

            executor.close();

            assertRestored(executor, capacity, 1, 1);
        }
    }

    @Test
    void concurrentDispatchNeverExceedsAdmissionLimit()
            throws Exception {

        int callers = 16;
        int workers = 2;

        var capacity = new ExtractionCapacity(workers);

        var start = new CyclicBarrier(callers);

        var entered = new CountDownLatch(workers);
        var release = new CountDownLatch(1);

        var active = new AtomicInteger();
        var peak = new AtomicInteger();

        supplyClaims();

        when(worker.execute(any(), any()))
                .thenAnswer(invocation -> {

                    int current = active.incrementAndGet();

                    peak.accumulateAndGet(current, Math::max);

                    entered.countDown();

                    try {

                        await(release);

                        return ExecutionOutcome.SUCCEEDED;

                    } finally {
                        active.decrementAndGet();
                    }
                });

        try (var executor = executor(capacity, workers);
             var callersPool =
                     Executors.newFixedThreadPool(callers)) {

            try {

                var futures =
                        new ArrayList<Future<DispatchOutcome>>();

                for (int i = 0; i < callers; i++) {

                    futures.add(callersPool.submit(() -> {

                        start.await(10, TimeUnit.SECONDS);

                        return executor.dispatchOne("fixture");
                    }));
                }

                int submitted = 0;
                int rejected = 0;

                for (var future : futures) {

                    var outcome =
                            future.get(10, TimeUnit.SECONDS);

                    if (outcome == DispatchOutcome.SUBMITTED) {
                        submitted++;

                    } else {

                        assertThat(outcome).isEqualTo(
                                DispatchOutcome.WORKER_SATURATED);

                        rejected++;
                    }
                }

                await(entered);

                assertThat(submitted).isEqualTo(workers);

                assertThat(rejected)
                        .isEqualTo(callers - workers);

                assertThat(peak.get()).isEqualTo(workers);

                assertThat(executor.outstandingJobs())
                        .isEqualTo(workers);

                assertThat(executor.queuedTasks())
                        .isBetween(0, workers);

                verify(repository, times(workers))
                        .claimNext("fixture");

                System.out.printf(
                        "EXECUTOR_CONTENTION callers=%d "
                                + "submitted=%d rejected=%d peak=%d%n",
                        callers, submitted, rejected, peak.get());

            } finally {
                release.countDown();
            }

            executor.close();

            assertThat(active.get()).isZero();

            assertRestored(
                    executor, capacity, workers, workers);
        }
    }

    @Test
    void executesOnDedicatedWorkerThread()
            throws Exception {

        var capacity = new ExtractionCapacity(1);

        Thread caller = Thread.currentThread();

        var actual = new AtomicReference<Thread>();

        supplyClaims();

        when(worker.execute(any(), any()))
                .thenAnswer(invocation -> {

                    actual.set(Thread.currentThread());

                    return ExecutionOutcome.SUCCEEDED;
                });

        try (var executor = executor(capacity, 1)) {

            assertThat(executor.dispatchOne("fixture"))
                    .isEqualTo(DispatchOutcome.SUBMITTED);

            executor.close();

            assertThat(actual.get())
                    .isNotNull()
                    .isNotSameAs(caller);

            assertThat(actual.get().getName())
                    .startsWith("docgrid-job-worker-");

            assertRestored(executor, capacity, 1, 1);
        }
    }

    @Test
    void shutdownDrainsAcceptedWorkAndRejectsNewClaims()
            throws Exception {

        var capacity = new ExtractionCapacity(1);

        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);

        supplyClaims();

        when(worker.execute(any(), any()))
                .thenAnswer(invocation -> {

                    entered.countDown();

                    await(release);

                    return ExecutionOutcome.SUCCEEDED;
                });

        try (var executor = executor(capacity, 1);
             var shutdownPool =
                     Executors.newSingleThreadExecutor()) {

            try {

                assertThat(executor.dispatchOne("fixture"))
                        .isEqualTo(DispatchOutcome.SUBMITTED);

                await(entered);

                var shutdown =
                        shutdownPool.submit(executor::close);

                long deadline = System.nanoTime()
                        + TimeUnit.SECONDS.toNanos(5);

                DispatchOutcome outcome;

                do {

                    outcome = executor.dispatchOne("fixture");

                    if (outcome == DispatchOutcome.STOPPED) {
                        break;
                    }

                    assertThat(outcome).isEqualTo(
                            DispatchOutcome.WORKER_SATURATED);

                    Thread.sleep(5);

                } while (System.nanoTime() < deadline);

                assertThat(outcome)
                        .isEqualTo(DispatchOutcome.STOPPED);

                assertThat(shutdown.isDone()).isFalse();

                verify(repository, times(1))
                        .claimNext("fixture");

                release.countDown();

                shutdown.get(10, TimeUnit.SECONDS);

                assertThat(executor.isTerminated()).isTrue();

                assertThat(executor.dispatchOne("fixture"))
                        .isEqualTo(DispatchOutcome.STOPPED);

                assertRestored(executor, capacity, 1, 1);

            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void rejectsDispatchInsideActiveTransaction() {

        var capacity = new ExtractionCapacity(1);

        try (var executor = executor(capacity, 1)) {

            boolean previous = TransactionSynchronizationManager
                    .isActualTransactionActive();

            TransactionSynchronizationManager
                    .setActualTransactionActive(true);

            try {

                assertThatThrownBy(() ->
                        executor.dispatchOne("fixture"))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining(
                                "no active transaction");

            } finally {

                TransactionSynchronizationManager
                        .setActualTransactionActive(previous);
            }

            assertRestored(executor, capacity, 1, 1);

            verifyNoInteractions(repository, worker);
        }
    }

    @Test
    void rejectsBlankWorkerIdentity() {

        var capacity = new ExtractionCapacity(1);

        try (var executor = executor(capacity, 1)) {

            assertThatThrownBy(() ->
                    executor.dispatchOne(" "))
                    .isInstanceOf(IllegalArgumentException.class);

            assertRestored(executor, capacity, 1, 1);

            verifyNoInteractions(repository, worker);
        }
    }

    @Test
    void heartbeatRegistrationSpansWorkerExecution() {

        var capacity = new ExtractionCapacity(1);
        var claim = newClaim();

        var registration =
                mock(JobLeaseHeartbeat.Registration.class);

        when(repository.claimNext("fixture"))
                .thenReturn(Optional.of(claim));

        when(heartbeat.register(claim))
                .thenReturn(registration);

        when(worker.execute(eq(claim), any()))
                .thenReturn(ExecutionOutcome.SUCCEEDED);

        try (var executor = executor(capacity, 1)) {

            assertThat(executor.dispatchOne("fixture"))
                    .isEqualTo(DispatchOutcome.SUBMITTED);

            executor.close();

            var order = inOrder(
                    repository, heartbeat, worker, registration);

            order.verify(repository).claimNext("fixture");
            order.verify(heartbeat).register(claim);
            order.verify(worker).execute(eq(claim), any());
            order.verify(registration).close();

            assertRestored(executor, capacity, 1, 1);
        }
    }

    @Test
    void workerFailureClosesHeartbeatRegistration() {

        var capacity = new ExtractionCapacity(1);
        var claim = newClaim();

        var registration =
                mock(JobLeaseHeartbeat.Registration.class);

        when(repository.claimNext("fixture"))
                .thenReturn(Optional.of(claim));

        when(heartbeat.register(claim))
                .thenReturn(registration);

        when(worker.execute(eq(claim), any()))
                .thenThrow(new IllegalStateException(
                        "Injected worker failure"));

        try (var executor = executor(capacity, 1)) {

            assertThat(executor.dispatchOne("fixture"))
                    .isEqualTo(DispatchOutcome.SUBMITTED);

            executor.close();

            verify(registration).close();

            assertRestored(executor, capacity, 1, 1);
        }
    }

    @Test
    void heartbeatRegistrationFailureRestoresCapacity() {

        var capacity = new ExtractionCapacity(1);
        var claim = newClaim();

        when(repository.claimNext("fixture"))
                .thenReturn(Optional.of(claim));

        when(heartbeat.register(claim))
                .thenThrow(new IllegalStateException(
                        "Injected registration failure"));

        try (var executor = executor(capacity, 1)) {

            assertThat(executor.dispatchOne("fixture"))
                    .isEqualTo(DispatchOutcome.SUBMITTED);

            executor.close();

            verifyNoInteractions(worker);

            // Claim remains recoverable through lease expiry.
            verify(repository, never())
                    .complete(any(), any(), anyString());

            verify(repository, never())
                    .fail(any(), any(), anyString(), anyBoolean());

            assertRestored(executor, capacity, 1, 1);
        }
    }

    @Test
    void emptyQueueDoesNotRegisterHeartbeat() {

        var capacity = new ExtractionCapacity(1);

        when(repository.claimNext("fixture"))
                .thenReturn(Optional.empty());

        try (var executor = executor(capacity, 1)) {

            assertThat(executor.dispatchOne("fixture"))
                    .isEqualTo(DispatchOutcome.EMPTY);

            verifyNoInteractions(heartbeat);

            assertRestored(executor, capacity, 1, 1);
        }
    }

    private BoundedJobExecutor executor(
            ExtractionCapacity capacity,
            int workers) {

        return new BoundedJobExecutor(
                repository, worker, heartbeat, capacity, workers);
    }

    private void supplyClaims() {

        when(repository.claimNext(anyString()))
                .thenAnswer(invocation ->
                        Optional.of(newClaim()));
    }

    private static JobClaim newClaim() {

        return new JobClaim(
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
    }

    private static void await(CountDownLatch latch)
            throws InterruptedException {

        if (!latch.await(15, TimeUnit.SECONDS)) {

            throw new AssertionError(
                    "Synchronization latch timed out");
        }
    }

    private static void assertRestored(
            BoundedJobExecutor executor,
            ExtractionCapacity capacity,
            int workerSlots,
            int extractionSlots) {

        assertThat(executor.availableWorkerSlots())
                .isEqualTo(workerSlots);

        assertThat(executor.outstandingJobs()).isZero();

        assertThat(executor.queuedTasks()).isZero();

        assertThat(capacity.availablePermits())
                .isEqualTo(extractionSlots);
    }
}
