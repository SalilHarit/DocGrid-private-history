package com.codeforgelabs.docgrid.job.application;

import com.codeforgelabs.docgrid.job.infrastructure.JobLifecycleRepository;

import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
@Profile("dev")
@ConditionalOnProperty(
        prefix = "docgrid.jobs",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = false)
public class JobScheduling implements AutoCloseable {

    private static final Logger log =
            LoggerFactory.getLogger(JobScheduling.class);

    private final BoundedJobExecutor executor;

    private final JobLifecycleRepository repository;

    private final ScheduledThreadPoolExecutor dispatcher;

    private final ScheduledThreadPoolExecutor recovery;

    private final long dispatchIntervalMillis;

    private final long recoveryIntervalMillis;

    private final int recoveryBatch;

    private final String workerId =
            "docgrid-" + UUID.randomUUID();

    private final Object lifecycle = new Object();

    private volatile boolean closed;

    private boolean started;

    @Value("${docgrid.jobs.local-dispatch-enabled:true}")
    private boolean localDispatchEnabled = true;

    public JobScheduling(
            BoundedJobExecutor executor,
            JobLifecycleRepository repository,
            @Value("${docgrid.jobs.dispatch-interval:500ms}")
            Duration dispatchInterval,
            @Value("${docgrid.jobs.recovery-interval:5s}")
            Duration recoveryInterval,
            @Value("${docgrid.jobs.recovery-batch:16}")
            int recoveryBatch) {

        this.executor = Objects.requireNonNull(executor);
        this.repository = Objects.requireNonNull(repository);

        this.dispatchIntervalMillis =
                validateInterval(dispatchInterval);

        this.recoveryIntervalMillis =
                validateInterval(recoveryInterval);

        if (recoveryBatch < 1 || recoveryBatch > 100) {

            throw new IllegalArgumentException(
                    "Recovery batch must be between 1 and 100");
        }

        this.recoveryBatch = recoveryBatch;

        this.dispatcher = scheduler(
                "docgrid-job-dispatcher");

        this.recovery = scheduler(
                "docgrid-job-recovery");
    }

    @PostConstruct
    public void start() {

        synchronized (lifecycle) {

            if (closed) {

                throw new IllegalStateException(
                        "Job scheduling is closed");
            }

            if (started) {
                return;
            }

            started = true;

            if (localDispatchEnabled) dispatcher.scheduleWithFixedDelay(
                    this::dispatchSafely,
                    0,
                    dispatchIntervalMillis,
                    TimeUnit.MILLISECONDS);

            recovery.scheduleWithFixedDelay(
                    this::recoverSafely,
                    0,
                    recoveryIntervalMillis,
                    TimeUnit.MILLISECONDS);

            log.info(
                    "Job scheduling started for worker {}",
                    workerId);
        }
    }

    public int dispatchCycle() {

        requireNoTransaction();

        if (!localDispatchEnabled) return 0;
        int submitted = 0;

        // Bound the amount of work performed by one polling cycle.
        for (int i = 0; i < executor.limit(); i++) {

            if (closed) {
                break;
            }

            var outcome = executor.dispatchOne(workerId);

            if (outcome !=
                    BoundedJobExecutor.DispatchOutcome.SUBMITTED) {

                break;
            }

            submitted++;
        }

        return submitted;
    }

    public int recoveryCycle() {

        requireNoTransaction();

        int recovered = 0;

        for (int i = 0; i < recoveryBatch; i++) {

            if (closed || !repository.recoverExpired()) {
                break;
            }

            recovered++;
        }

        return recovered;
    }

    private void dispatchSafely() {

        try {

            dispatchCycle();

        } catch (RuntimeException failure) {

            // An exception must not suppress future polling cycles.
            log.warn(
                    "Job dispatch cycle failed: {}",
                    failure.getClass().getSimpleName());
        }
    }

    private void recoverSafely() {

        try {

            int recovered = recoveryCycle();

            if (recovered > 0) {

                log.info(
                        "Recovered {} expired job attempts",
                        recovered);
            }

        } catch (RuntimeException failure) {

            log.warn(
                    "Job recovery cycle failed: {}",
                    failure.getClass().getSimpleName());
        }
    }

    private static void requireNoTransaction() {

        if (TransactionSynchronizationManager
                .isActualTransactionActive()) {

            throw new IllegalStateException(
                    "Job scheduling requires no active transaction");
        }
    }

    private static long validateInterval(Duration interval) {

        Objects.requireNonNull(interval);

        if (interval.compareTo(Duration.ofMillis(1)) < 0
                || interval.compareTo(Duration.ofMinutes(5)) > 0) {

            throw new IllegalArgumentException(
                    "Scheduling interval must be between 1ms and 5m");
        }

        return interval.toMillis();
    }

    private static ScheduledThreadPoolExecutor scheduler(
            String name) {

        var scheduler = new ScheduledThreadPoolExecutor(
                1,
                task -> {

                    Thread thread = new Thread(task, name);

                    thread.setDaemon(false);

                    return thread;
                });

        scheduler.setRemoveOnCancelPolicy(true);

        scheduler.setContinueExistingPeriodicTasksAfterShutdownPolicy(
                false);

        scheduler.setExecuteExistingDelayedTasksAfterShutdownPolicy(
                false);

        return scheduler;
    }

    @Override
    @PreDestroy
    public void close() {

        synchronized (lifecycle) {

            closed = true;

            dispatcher.shutdown();

            recovery.shutdown();
        }

        awaitShutdown(dispatcher, "dispatcher");

        awaitShutdown(recovery, "recovery");
    }

    private static void awaitShutdown(
            ScheduledThreadPoolExecutor scheduler,
            String name) {

        try {

            if (!scheduler.awaitTermination(
                    15, TimeUnit.SECONDS)) {

                log.warn(
                        "Job {} scheduler still draining",
                        name);
            }

        } catch (InterruptedException interrupted) {

            Thread.currentThread().interrupt();
        }
    }
}