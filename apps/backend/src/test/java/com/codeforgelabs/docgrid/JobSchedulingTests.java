package com.codeforgelabs.docgrid;

import com.codeforgelabs.docgrid.job.application.BoundedJobExecutor;
import com.codeforgelabs.docgrid.job.application.BoundedJobExecutor.DispatchOutcome;
import com.codeforgelabs.docgrid.job.application.JobScheduling;
import com.codeforgelabs.docgrid.job.infrastructure.JobLifecycleRepository;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@Timeout(45)
class JobSchedulingTests {

    private final BoundedJobExecutor executor =
            mock(BoundedJobExecutor.class);

    private final JobLifecycleRepository repository =
            mock(JobLifecycleRepository.class);

    @Test
    void dispatchCycleIsBoundedByWorkerLimit() {

        when(executor.limit()).thenReturn(2);

        when(executor.dispatchOne(anyString()))
                .thenReturn(DispatchOutcome.SUBMITTED);

        try (var scheduling = scheduling()) {

            assertThat(scheduling.dispatchCycle())
                    .isEqualTo(2);

            verify(executor, times(2))
                    .dispatchOne(anyString());
        }
    }

    @Test
    void workerSaturationStopsDispatchCycle() {

        when(executor.limit()).thenReturn(4);

        when(executor.dispatchOne(anyString()))
                .thenReturn(
                        DispatchOutcome.SUBMITTED,
                        DispatchOutcome.WORKER_SATURATED);

        try (var scheduling = scheduling()) {

            assertThat(scheduling.dispatchCycle())
                    .isEqualTo(1);

            verify(executor, times(2))
                    .dispatchOne(anyString());
        }
    }

    @Test
    void extractionSaturationStopsDispatchCycle() {

        when(executor.limit()).thenReturn(2);

        when(executor.dispatchOne(anyString()))
                .thenReturn(
                        DispatchOutcome.EXTRACTION_SATURATED);

        try (var scheduling = scheduling()) {

            assertThat(scheduling.dispatchCycle())
                    .isZero();

            verify(executor).dispatchOne(anyString());
        }
    }

    @Test
    void emptyQueueStopsDispatchCycle() {

        when(executor.limit()).thenReturn(2);

        when(executor.dispatchOne(anyString()))
                .thenReturn(DispatchOutcome.EMPTY);

        try (var scheduling = scheduling()) {

            assertThat(scheduling.dispatchCycle())
                    .isZero();

            verify(executor).dispatchOne(anyString());
        }
    }

    @Test
    void recoveryCycleRespectsBatchLimit() {

        when(repository.recoverExpired())
                .thenReturn(true);

        try (var scheduling = scheduling()) {

            assertThat(scheduling.recoveryCycle())
                    .isEqualTo(3);

            verify(repository, times(3))
                    .recoverExpired();
        }
    }

    @Test
    void emptyRecoveryQueueStopsCycle() {

        when(repository.recoverExpired())
                .thenReturn(true, false);

        try (var scheduling = scheduling()) {

            assertThat(scheduling.recoveryCycle())
                    .isEqualTo(1);

            verify(repository, times(2))
                    .recoverExpired();
        }
    }

    @Test
    void dispatchExceptionDoesNotSuppressFuturePolling()
            throws Exception {

        var recovered = new CountDownLatch(1);

        when(executor.limit()).thenReturn(1);

        when(executor.dispatchOne(anyString()))
                .thenThrow(new DataAccessResourceFailureException(
                        "Injected dispatch outage"))
                .thenAnswer(invocation -> {

                    recovered.countDown();

                    return DispatchOutcome.EMPTY;
                });

        try (var scheduling = scheduling()) {

            scheduling.start();

            assertThat(recovered.await(
                    5, TimeUnit.SECONDS)).isTrue();

            verify(executor, atLeast(2))
                    .dispatchOne(anyString());
        }
    }

    @Test
    void recoveryExceptionDoesNotSuppressFuturePolling()
            throws Exception {

        var recovered = new CountDownLatch(1);

        when(repository.recoverExpired())
                .thenThrow(new DataAccessResourceFailureException(
                        "Injected recovery outage"))
                .thenAnswer(invocation -> {

                    recovered.countDown();

                    return false;
                });

        try (var scheduling = scheduling()) {

            scheduling.start();

            assertThat(recovered.await(
                    5, TimeUnit.SECONDS)).isTrue();

            verify(repository, atLeast(2))
                    .recoverExpired();
        }
    }

    @Test
    void blockedDispatchDoesNotPreventRecovery()
            throws Exception {

        var dispatchEntered = new CountDownLatch(1);
        var releaseDispatch = new CountDownLatch(1);
        var recoveryEntered = new CountDownLatch(1);

        var dispatchThread = new AtomicReference<Thread>();
        var recoveryThread = new AtomicReference<Thread>();

        when(executor.limit()).thenReturn(1);

        when(executor.dispatchOne(anyString()))
                .thenAnswer(invocation -> {

                    dispatchThread.set(Thread.currentThread());

                    dispatchEntered.countDown();

                    if (!releaseDispatch.await(
                            10, TimeUnit.SECONDS)) {

                        throw new IllegalStateException(
                                "Fixture timed out");
                    }

                    return DispatchOutcome.EMPTY;
                });

        when(repository.recoverExpired())
                .thenAnswer(invocation -> {

                    if (!dispatchEntered.await(
                            5, TimeUnit.SECONDS)) {

                        throw new IllegalStateException(
                                "Dispatch did not start");
                    }

                    recoveryThread.set(Thread.currentThread());

                    recoveryEntered.countDown();

                    return false;
                });

        try (var scheduling = scheduling()) {

            try {

                scheduling.start();

                assertThat(dispatchEntered.await(
                        5, TimeUnit.SECONDS)).isTrue();

                assertThat(recoveryEntered.await(
                        5, TimeUnit.SECONDS)).isTrue();

                assertThat(releaseDispatch.getCount())
                        .isEqualTo(1);

                assertThat(dispatchThread.get())
                        .isNotSameAs(recoveryThread.get());

                assertThat(dispatchThread.get().getName())
                        .isEqualTo("docgrid-job-dispatcher");

                assertThat(recoveryThread.get().getName())
                        .isEqualTo("docgrid-job-recovery");

                System.out.println(
                        "SCHEDULER_ISOLATION "
                        + "dispatch=blocked recovery=executed");

            } finally {
                releaseDispatch.countDown();
            }
        }
    }

    @Test
    void shutdownPreventsFurtherCycles()
            throws Exception {

        var dispatched = new CountDownLatch(1);
        var recovered = new CountDownLatch(1);

        when(executor.limit()).thenReturn(1);

        when(executor.dispatchOne(anyString()))
                .thenAnswer(invocation -> {

                    dispatched.countDown();

                    return DispatchOutcome.EMPTY;
                });

        when(repository.recoverExpired())
                .thenAnswer(invocation -> {

                    recovered.countDown();

                    return false;
                });

        try (var scheduling = scheduling()) {

            scheduling.start();

            assertThat(dispatched.await(
                    5, TimeUnit.SECONDS)).isTrue();

            assertThat(recovered.await(
                    5, TimeUnit.SECONDS)).isTrue();

            scheduling.close();

            clearInvocations(executor, repository);

            assertThat(scheduling.dispatchCycle())
                    .isZero();

            assertThat(scheduling.recoveryCycle())
                    .isZero();

            verify(executor, never())
                    .dispatchOne(anyString());

            verifyNoInteractions(repository);

            assertThatThrownBy(scheduling::start)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("closed");
        }
    }

    @Test
    void rejectsCyclesInsideActiveTransaction() {

        try (var scheduling = scheduling()) {

            boolean previous = TransactionSynchronizationManager
                    .isActualTransactionActive();

            TransactionSynchronizationManager
                    .setActualTransactionActive(true);

            try {

                assertThatThrownBy(scheduling::dispatchCycle)
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining(
                                "no active transaction");

                assertThatThrownBy(scheduling::recoveryCycle)
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining(
                                "no active transaction");

            } finally {

                TransactionSynchronizationManager
                        .setActualTransactionActive(previous);
            }

            verifyNoInteractions(executor, repository);
        }
    }

    @Test
    void rejectsInvalidConfiguration() {

        assertThatThrownBy(() ->
                new JobScheduling(
                        executor, repository,
                        Duration.ZERO,
                        Duration.ofSeconds(1), 3))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() ->
                new JobScheduling(
                        executor, repository,
                        Duration.ofSeconds(1),
                        Duration.ofMinutes(6), 3))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() ->
                new JobScheduling(
                        executor, repository,
                        Duration.ofSeconds(1),
                        Duration.ofSeconds(1), 0))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() ->
                new JobScheduling(
                        executor, repository,
                        Duration.ofSeconds(1),
                        Duration.ofSeconds(1), 101))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private JobScheduling scheduling() {

        return new JobScheduling(
                executor,
                repository,
                Duration.ofMillis(25),
                Duration.ofMillis(25),
                3);
    }
}
