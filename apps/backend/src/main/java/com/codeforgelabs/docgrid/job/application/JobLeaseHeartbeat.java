package com.codeforgelabs.docgrid.job.application;

import com.codeforgelabs.docgrid.job.infrastructure.JobLifecycleRepository;
import com.codeforgelabs.docgrid.job.infrastructure.JobLifecycleRepository.JobClaim;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("dev")
public class JobLeaseHeartbeat implements AutoCloseable {

    private static final Logger log =
            LoggerFactory.getLogger(JobLeaseHeartbeat.class);

    private final JobLifecycleRepository repository;

    private final ScheduledThreadPoolExecutor scheduler;

    private final long intervalMillis;

    private final int limit;

    private final Object lifecycle = new Object();

    private final Map<UUID, Registration> active =
            new HashMap<>();

    private boolean closed;

    public JobLeaseHeartbeat(
            JobLifecycleRepository repository,
            @Value("${docgrid.jobs.workers:2}") int workers,
            @Value("${docgrid.jobs.heartbeat-interval:15s}")
            Duration interval) {

        this.repository = Objects.requireNonNull(repository);

        Objects.requireNonNull(interval);

        if (workers < 1) {
            throw new IllegalArgumentException(
                    "Heartbeat capacity must be positive");
        }

        if (interval.compareTo(Duration.ofMillis(1)) < 0
                || interval.compareTo(Duration.ofSeconds(15)) > 0) {

            throw new IllegalArgumentException(
                    "Heartbeat interval must be between 1ms and 15s");
        }

        this.intervalMillis = interval.toMillis();
        this.limit = workers;

        AtomicInteger sequence = new AtomicInteger();

        this.scheduler = new ScheduledThreadPoolExecutor(
                workers,
                task -> {
                    Thread thread = new Thread(
                            task,
                            "docgrid-job-heartbeat-"
                                    + sequence.incrementAndGet());

                    thread.setDaemon(false);

                    return thread;
                });

        scheduler.setRemoveOnCancelPolicy(true);

        scheduler.setContinueExistingPeriodicTasksAfterShutdownPolicy(
                false);

        scheduler.setExecuteExistingDelayedTasksAfterShutdownPolicy(
                false);
    }

    public Registration register(JobClaim claim) {

        Objects.requireNonNull(claim);
        Objects.requireNonNull(claim.jobId());
        Objects.requireNonNull(claim.leaseToken());

        synchronized (lifecycle) {

            if (closed) {
                throw new IllegalStateException(
                        "Heartbeat scheduler is closed");
            }

            if (active.containsKey(claim.leaseToken())) {
                throw new IllegalStateException(
                        "Attempt already registered");
            }

            if (active.size() >= limit) {
                throw new IllegalStateException(
                        "Heartbeat capacity exhausted");
            }

            Registration registration =
                    new Registration(claim);

            active.put(claim.leaseToken(), registration);

            try {

                registration.future =
                        scheduler.scheduleWithFixedDelay(
                                registration::renew,
                                intervalMillis,
                                intervalMillis,
                                TimeUnit.MILLISECONDS);

                return registration;

            } catch (RuntimeException failure) {

                active.remove(claim.leaseToken(), registration);

                throw failure;
            }
        }
    }

    public int activeRegistrations() {
        synchronized (lifecycle) {
            return active.size();
        }
    }

    public int queuedTasks() {
        return scheduler.getQueue().size();
    }

    public final class Registration implements AutoCloseable {

        private final JobClaim claim;

        private volatile boolean stopped;

        private volatile boolean leaseLost;

        private ScheduledFuture<?> future;

        private Registration(JobClaim claim) {
            this.claim = claim;
        }

        public boolean leaseLost() {
            return leaseLost;
        }

        private void renew() {

            if (stopped) {
                return;
            }

            try {

                boolean renewed = repository.heartbeat(
                        claim.jobId(),
                        claim.leaseToken());

                if (!renewed) {

                    leaseLost = true;

                    log.debug(
                            "Heartbeat rejected for job {} attempt {}",
                            claim.jobId(),
                            claim.attemptNumber());

                    close();
                }

            } catch (RuntimeException failure) {

                // An exception does not establish lease ownership
                // or lease loss. Retry on the next scheduled tick.

                log.warn(
                        "Heartbeat state unconfirmed for job {}: {}",
                        claim.jobId(),
                        failure.getClass().getSimpleName());
            }
        }

        @Override
        public void close() {

            synchronized (lifecycle) {

                if (stopped) {
                    return;
                }

                stopped = true;

                active.remove(claim.leaseToken(), this);

                if (future != null) {
                    future.cancel(false);
                }
            }
        }
    }

    @Override
    @PreDestroy
    public void close() {

        synchronized (lifecycle) {

            if (!closed) {

                closed = true;

                for (Registration registration :
                        java.util.List.copyOf(active.values())) {

                    registration.close();
                }

                scheduler.shutdown();
            }
        }

        try {

            if (!scheduler.awaitTermination(
                    15, TimeUnit.SECONDS)) {

                log.warn(
                        "Heartbeat scheduler still draining");
            }

        } catch (InterruptedException interrupted) {

            Thread.currentThread().interrupt();
        }
    }
}
