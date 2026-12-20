package com.codeforgelabs.docgrid;

import com.codeforgelabs.docgrid.job.application.BoundedJobExecutor;
import com.codeforgelabs.docgrid.job.application.JobExecutionWorker;
import com.codeforgelabs.docgrid.job.application.JobLeaseHeartbeat;
import com.codeforgelabs.docgrid.job.application.JobScheduling;
import com.codeforgelabs.docgrid.job.infrastructure.JobLifecycleRepository;
import com.codeforgelabs.docgrid.job.infrastructure.JobLifecycleRepository.JobClaim;
import com.codeforgelabs.docgrid.processing.ExtractionCapacity;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@Timeout(60)
class JobContextLifecycleTests {

    @Test
    void schedulingIsDisabledByDefault() {

        assertDisabled("dev", Map.of());
    }

    @Test
    void schedulingCanBeExplicitlyDisabled() {

        assertDisabled(
                "dev",
                Map.of("docgrid.jobs.enabled", "false"));
    }

    @Test
    void schedulingRemainsDisabledOutsideDevProfile() {

        assertDisabled(
                "non-dev-test",
                Map.of("docgrid.jobs.enabled", "true"));
    }

    @Test
    void enabledSchedulingAutomaticallyPollsRepository() {

        var repository = mock(JobLifecycleRepository.class);
        var worker = mock(JobExecutionWorker.class);

        when(repository.claimNext(anyString()))
                .thenReturn(Optional.empty());

        try (var context = startContext(
                "dev", enabledProperties(),
                repository, worker)) {

            assertThat(context.getBeansOfType(
                    JobScheduling.class)).hasSize(1);

            verify(repository, timeout(5000).atLeast(2))
                    .claimNext(anyString());

            verify(repository, timeout(5000).atLeast(2))
                    .recoverExpired();

            verifyNoInteractions(worker);
        }
    }

    @Test
    void contextShutdownDrainsWorkerBeforeStoppingHeartbeat()
            throws Exception {

        var repository = mock(JobLifecycleRepository.class);
        var worker = mock(JobExecutionWorker.class);

        UUID job = UUID.randomUUID();
        UUID token = UUID.randomUUID();

        var claim = mock(JobClaim.class);

        when(claim.jobId()).thenReturn(job);
        when(claim.leaseToken()).thenReturn(token);
        when(claim.attemptNumber()).thenReturn(1);

        when(repository.claimNext(anyString()))
                .thenReturn(Optional.of(claim))
                .thenReturn(Optional.empty());

        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);

        var renewals = new AtomicInteger();

        when(repository.heartbeat(job, token))
                .thenAnswer(invocation -> {

                    renewals.incrementAndGet();

                    return true;
                });

        when(worker.execute(eq(claim), any()))
                .thenAnswer(invocation -> {

                    entered.countDown();

                    if (!release.await(
                            20, TimeUnit.SECONDS)) {

                        throw new IllegalStateException(
                                "Shutdown fixture timed out");
                    }

                    return JobExecutionWorker
                            .ExecutionOutcome.SUCCEEDED;
                });

        var context = startContext(
                "dev", enabledProperties(),
                repository, worker);

        var closer = Executors.newSingleThreadExecutor();

        try {

            var executor = context.getBean(
                    BoundedJobExecutor.class);

            var scheduling = context.getBean(
                    JobScheduling.class);

            var heartbeat = context.getBean(
                    JobLeaseHeartbeat.class);

            var capacity = context.getBean(
                    ExtractionCapacity.class);

            assertThat(entered.await(
                    5, TimeUnit.SECONDS)).isTrue();

            assertThat(executor.availableWorkerSlots())
                    .isZero();

            assertThat(capacity.availablePermits())
                    .isZero();

            var shutdown = closer.submit(context::close);

            long deadline = System.nanoTime()
                    + TimeUnit.SECONDS.toNanos(5);

            while (executor.dispatchOne("shutdown-probe")
                    != BoundedJobExecutor
                        .DispatchOutcome.STOPPED) {

                assertThat(System.nanoTime())
                        .isLessThan(deadline);

                Thread.sleep(10);
            }

            assertThat(shutdown.isDone()).isFalse();

            assertThat(scheduling.dispatchCycle())
                    .isZero();

            assertThat(scheduling.recoveryCycle())
                    .isZero();

            int before = renewals.get();

            deadline = System.nanoTime()
                    + TimeUnit.SECONDS.toNanos(5);

            while (renewals.get() < before + 2) {

                assertThat(System.nanoTime())
                        .isLessThan(deadline);

                Thread.sleep(10);
            }

            assertThat(shutdown.isDone()).isFalse();

            System.out.println(
                    "CONTEXT_DRAIN dispatch=stopped"
                    + " worker=active"
                    + " heartbeatRenewals="
                    + (renewals.get() - before));

            release.countDown();

            shutdown.get(10, TimeUnit.SECONDS);

            assertThat(executor.isTerminated()).isTrue();

            assertThat(executor.availableWorkerSlots())
                    .isEqualTo(executor.limit());

            assertThat(capacity.availablePermits())
                    .isEqualTo(capacity.limit());

            org.assertj.core.api.Assertions
                    .assertThatThrownBy(
                            () -> heartbeat.register(claim))
                    .isInstanceOf(IllegalStateException.class);

            verify(worker, times(1))
                    .execute(eq(claim), any());

            System.out.println(
                    "CONTEXT_SHUTDOWN worker=terminated"
                    + " heartbeat=closed"
                    + " workerPermits="
                    + executor.availableWorkerSlots()
                    + " extractionPermits="
                    + capacity.availablePermits());

        } finally {

            release.countDown();

            closer.shutdown();

            try {

                closer.awaitTermination(
                        40, TimeUnit.SECONDS);

            } finally {

                context.close();
            }
        }
    }

    private void assertDisabled(
            String profile,
            Map<String, Object> properties) {

        var repository = mock(JobLifecycleRepository.class);
        var worker = mock(JobExecutionWorker.class);

        try (var context = startContext(
                profile, properties,
                repository, worker)) {

            assertThat(context.getBeansOfType(
                    JobScheduling.class)).isEmpty();

            verifyNoInteractions(repository, worker);
        }
    }

    private static Map<String, Object> enabledProperties() {

        return Map.of(
                "docgrid.jobs.enabled", "true",
                "docgrid.jobs.workers", "1",
                "docgrid.jobs.dispatch-interval", "25ms",
                "docgrid.jobs.recovery-interval", "25ms",
                "docgrid.jobs.heartbeat-interval", "25ms");
    }

    private AnnotationConfigApplicationContext startContext(
            String profile,
            Map<String, Object> properties,
            JobLifecycleRepository repository,
            JobExecutionWorker worker) {

        var context = new AnnotationConfigApplicationContext();

        try {

            context.getEnvironment()
                    .setActiveProfiles(profile);

            context.getEnvironment()
                    .getPropertySources()
                    .addFirst(new MapPropertySource(
                            "job-lifecycle-test",
                            properties));

            context.addBeanFactoryPostProcessor(factory ->
                    factory.setConversionService(
                            ApplicationConversionService
                                    .getSharedInstance()));

            context.registerBean(
                    JobLifecycleRepository.class,
                    () -> repository);

            context.registerBean(
                    JobExecutionWorker.class,
                    () -> worker);

            context.registerBean(
                    ExtractionCapacity.class,
                    () -> new ExtractionCapacity(1));

            context.register(
                    JobLeaseHeartbeat.class,
                    BoundedJobExecutor.class,
                    JobScheduling.class);

            context.refresh();

            return context;

        } catch (RuntimeException failure) {

            context.close();

            throw failure;
        }
    }
}
