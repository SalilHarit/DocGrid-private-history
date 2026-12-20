package com.codeforgelabs.docgrid;

import com.codeforgelabs.docgrid.job.application.JobLeaseHeartbeat;
import com.codeforgelabs.docgrid.job.infrastructure.JobLifecycleRepository;
import com.codeforgelabs.docgrid.job.infrastructure.JobLifecycleRepository.JobClaim;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.dao.DataAccessResourceFailureException;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@Timeout(25)
class JobLeaseHeartbeatTests {

    private final JobLifecycleRepository repository =
            mock(JobLifecycleRepository.class);

    @Test
    void renewsPeriodically() throws Exception {

        JobClaim claim = claim();
        CountDownLatch renewals = new CountDownLatch(3);

        when(repository.heartbeat(
                claim.jobId(), claim.leaseToken()))
                .thenAnswer(invocation -> {
                    renewals.countDown();
                    return true;
                });

        try (var scheduler = scheduler(1);
             var registration = scheduler.register(claim)) {

            assertThat(renewals.await(5, TimeUnit.SECONDS))
                    .isTrue();

            assertThat(registration.leaseLost()).isFalse();
            assertThat(scheduler.activeRegistrations())
                    .isEqualTo(1);
        }
    }

    @Test
    void renewsOnDedicatedThread() throws Exception {

        JobClaim claim = claim();
        Thread caller = Thread.currentThread();

        AtomicReference<Thread> actual =
                new AtomicReference<>();

        CountDownLatch entered = new CountDownLatch(1);

        when(repository.heartbeat(
                claim.jobId(), claim.leaseToken()))
                .thenAnswer(invocation -> {
                    actual.set(Thread.currentThread());
                    entered.countDown();
                    return true;
                });

        try (var scheduler = scheduler(1);
             var registration = scheduler.register(claim)) {

            assertThat(entered.await(5, TimeUnit.SECONDS))
                    .isTrue();

            assertThat(actual.get()).isNotSameAs(caller);

            assertThat(actual.get().getName())
                    .startsWith("docgrid-job-heartbeat-");
        }
    }

    @Test
    void renewsSeparateAttemptsConcurrently()
            throws Exception {

        JobClaim first = claim();
        JobClaim second = claim();

        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch secondEntered = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);

        when(repository.heartbeat(
                first.jobId(), first.leaseToken()))
                .thenAnswer(invocation -> {

                    firstEntered.countDown();

                    if (!releaseFirst.await(
                            10, TimeUnit.SECONDS)) {

                        throw new IllegalStateException(
                                "Fixture timed out");
                    }

                    return true;
                });

        when(repository.heartbeat(
                second.jobId(), second.leaseToken()))
                .thenAnswer(invocation -> {
                    secondEntered.countDown();
                    return true;
                });

        try (var scheduler = scheduler(2);
             var firstRegistration = scheduler.register(first)) {

            try {

                assertThat(firstEntered.await(
                        5, TimeUnit.SECONDS)).isTrue();

                try (var secondRegistration =
                             scheduler.register(second)) {

                    assertThat(secondEntered.await(
                            5, TimeUnit.SECONDS)).isTrue();

                    assertThat(releaseFirst.getCount())
                            .isEqualTo(1);
                }

            } finally {
                releaseFirst.countDown();
            }
        }
    }

    @Test
    void rejectedHeartbeatStopsRenewal() throws Exception {

        JobClaim claim = claim();

        when(repository.heartbeat(
                claim.jobId(), claim.leaseToken()))
                .thenReturn(false);

        try (var scheduler = scheduler(1);
             var registration = scheduler.register(claim)) {

            await(() -> scheduler.activeRegistrations() == 0);

            assertThat(registration.leaseLost()).isTrue();

            await(() -> scheduler.queuedTasks() == 0);

            verify(repository, times(1)).heartbeat(
                    claim.jobId(), claim.leaseToken());
        }
    }

    @Test
    void databaseExceptionDoesNotStopRenewal()
            throws Exception {

        JobClaim claim = claim();
        CountDownLatch recovered = new CountDownLatch(1);

        when(repository.heartbeat(
                claim.jobId(), claim.leaseToken()))
                .thenThrow(new DataAccessResourceFailureException(
                        "Injected database outage"))
                .thenAnswer(invocation -> {
                    recovered.countDown();
                    return true;
                });

        try (var scheduler = scheduler(1);
             var registration = scheduler.register(claim)) {

            assertThat(recovered.await(5, TimeUnit.SECONDS))
                    .isTrue();

            assertThat(registration.leaseLost()).isFalse();

            assertThat(scheduler.activeRegistrations())
                    .isEqualTo(1);

            verify(repository, atLeast(2)).heartbeat(
                    claim.jobId(), claim.leaseToken());
        }
    }

    @Test
    void rejectsDuplicateRegistration() {

        JobClaim claim = claim();

        try (var scheduler = slowScheduler(2);
             var registration = scheduler.register(claim)) {

            assertThatThrownBy(() -> scheduler.register(claim))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("already registered");

            assertThat(scheduler.activeRegistrations())
                    .isEqualTo(1);
        }
    }

    @Test
    void boundsRegistrationCapacity() {

        try (var scheduler = slowScheduler(2);
             var first = scheduler.register(claim());
             var second = scheduler.register(claim())) {

            assertThatThrownBy(
                    () -> scheduler.register(claim()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("capacity exhausted");

            assertThat(scheduler.activeRegistrations())
                    .isEqualTo(2);

            first.close();

            try (var replacement =
                         scheduler.register(claim())) {

                assertThat(scheduler.activeRegistrations())
                        .isEqualTo(2);
            }
        }
    }

    @Test
    void closeRemovesQueuedTasks() throws Exception {

        try (var scheduler = slowScheduler(1)) {

            var registration = scheduler.register(claim());

            assertThat(scheduler.queuedTasks()).isEqualTo(1);

            registration.close();
            registration.close();

            assertThat(scheduler.activeRegistrations())
                    .isZero();

            await(() -> scheduler.queuedTasks() == 0);

            assertThat(registration.leaseLost()).isFalse();

            verifyNoInteractions(repository);
        }
    }

    @Test
    void closingInFlightRenewalDoesNotInterruptIt()
            throws Exception {

        JobClaim claim = claim();

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);

        AtomicInteger interrupted = new AtomicInteger();

        when(repository.heartbeat(
                claim.jobId(), claim.leaseToken()))
                .thenAnswer(invocation -> {

                    entered.countDown();

                    try {

                        if (!release.await(
                                10, TimeUnit.SECONDS)) {

                            throw new IllegalStateException(
                                    "Fixture timed out");
                        }

                        return true;

                    } catch (InterruptedException failure) {

                        interrupted.incrementAndGet();
                        Thread.currentThread().interrupt();

                        return false;

                    } finally {
                        finished.countDown();
                    }
                });

        try (var scheduler = scheduler(1);
             var registration = scheduler.register(claim)) {

            try {

                assertThat(entered.await(5, TimeUnit.SECONDS))
                        .isTrue();

                registration.close();

                assertThat(scheduler.activeRegistrations())
                        .isZero();

                assertThat(finished.getCount()).isEqualTo(1);

            } finally {
                release.countDown();
            }

            assertThat(finished.await(5, TimeUnit.SECONDS))
                    .isTrue();

            assertThat(interrupted.get()).isZero();

            scheduler.close();

            verify(repository, times(1)).heartbeat(
                    claim.jobId(), claim.leaseToken());
        }
    }

    @Test
    void shutdownRejectsNewRegistrations() {

        try (var scheduler = slowScheduler(2)) {

            scheduler.register(claim());
            scheduler.register(claim());

            scheduler.close();
            scheduler.close();

            assertThat(scheduler.activeRegistrations())
                    .isZero();

            assertThat(scheduler.queuedTasks()).isZero();

            assertThatThrownBy(
                    () -> scheduler.register(claim()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("closed");

            verifyNoInteractions(repository);
        }
    }

    @Test
    void rejectsInvalidConfiguration() {

        assertThatThrownBy(() ->
                new JobLeaseHeartbeat(
                        repository, 0, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() ->
                new JobLeaseHeartbeat(
                        repository, 1, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() ->
                new JobLeaseHeartbeat(
                        repository, 1, Duration.ofMillis(-1)))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() ->
                new JobLeaseHeartbeat(
                        repository, 1, Duration.ofSeconds(16)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private JobLeaseHeartbeat scheduler(int workers) {

        return new JobLeaseHeartbeat(
                repository, workers, Duration.ofMillis(25));
    }

    private JobLeaseHeartbeat slowScheduler(int workers) {

        return new JobLeaseHeartbeat(
                repository, workers, Duration.ofSeconds(15));
    }

    private static JobClaim claim() {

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

    private static void await(BooleanSupplier condition)
            throws InterruptedException {

        long deadline = System.nanoTime()
                + TimeUnit.SECONDS.toNanos(5);

        while (!condition.getAsBoolean()
                && System.nanoTime() < deadline) {

            Thread.sleep(5);
        }

        assertThat(condition.getAsBoolean()).isTrue();
    }
}
