package com.codeforgelabs.docgrid.processing;

import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(20)
class ExtractionCapacityTests {

    @Test
    void rejectsInvalidCapacity() {
        assertThatThrownBy(() -> new ExtractionCapacity(0))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new ExtractionCapacity(-1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void boundsReservationsAndRejectsExcessDemand() {
        var capacity = new ExtractionCapacity(2);

        assertThat(capacity.limit()).isEqualTo(2);

        try (var first = capacity.tryReserve().orElseThrow();
             var second = capacity.tryReserve().orElseThrow()) {

            assertThat(capacity.availablePermits()).isZero();
            assertThat(capacity.tryReserve()).isEmpty();
        }

        assertThat(capacity.availablePermits()).isEqualTo(2);
    }

    @Test
    void closingUnusedReservationReturnsPermit() {
        var capacity = new ExtractionCapacity(1);

        var reservation = capacity.tryReserve().orElseThrow();

        assertThat(capacity.availablePermits()).isZero();

        reservation.close();

        assertThat(capacity.availablePermits()).isEqualTo(1);
    }

    @Test
    void repeatedCloseCannotInflateCapacity() {
        var capacity = new ExtractionCapacity(1);

        var reservation = capacity.tryReserve().orElseThrow();

        for (int i = 0; i < 100; i++) {
            reservation.close();
        }

        assertThat(capacity.availablePermits()).isEqualTo(1);
    }

    @Test
    void executionFailureReturnsPermit() {
        var capacity = new ExtractionCapacity(1);

        try (var reservation =
                     capacity.tryReserve().orElseThrow()) {

            assertThatThrownBy(() ->
                    reservation.execute(capacity, () -> {
                        throw new IllegalStateException(
                                "Injected processing failure");
                    }))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Injected processing failure");

            assertThat(capacity.availablePermits())
                    .isEqualTo(1);
        }

        assertThat(capacity.availablePermits()).isEqualTo(1);
    }

    @Test
    void closingExecutingReservationCannotReleasePermit()
            throws Exception {

        var capacity = new ExtractionCapacity(1);
        var reservation = capacity.tryReserve().orElseThrow();

        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);

        try (var executor = Executors.newSingleThreadExecutor()) {

            var future = executor.submit(() ->
                    reservation.execute(capacity, () -> {
                        entered.countDown();
                        await(release);
                        return 42;
                    }));

            try {
                assertThat(entered.await(5, TimeUnit.SECONDS))
                        .isTrue();

                reservation.close();
                reservation.close();

                assertThat(capacity.availablePermits()).isZero();
                assertThat(capacity.tryReserve()).isEmpty();

            } finally {
                release.countDown();
            }

            assertThat(future.get(5, TimeUnit.SECONDS))
                    .isEqualTo(42);
        }

        reservation.close();

        assertThat(capacity.availablePermits()).isEqualTo(1);
    }

    @Test
    void reservationCannotExecuteTwice() {
        var capacity = new ExtractionCapacity(1);

        try (var reservation =
                     capacity.tryReserve().orElseThrow()) {

            assertThat(reservation.execute(capacity, () -> 42))
                    .isEqualTo(42);

            assertThatThrownBy(() ->
                    reservation.execute(capacity, () -> 43))
                    .isInstanceOf(IllegalStateException.class);
        }

        assertThat(capacity.availablePermits()).isEqualTo(1);
    }

    @Test
    void reservationCannotCrossCapacityInstances() {
        var first = new ExtractionCapacity(1);
        var second = new ExtractionCapacity(1);

        try (var reservation =
                     first.tryReserve().orElseThrow()) {

            assertThatThrownBy(() ->
                    reservation.execute(second, () -> 42))
                    .isInstanceOf(IllegalArgumentException.class);

            assertThat(first.availablePermits()).isZero();
            assertThat(second.availablePermits()).isEqualTo(1);

            assertThat(reservation.execute(first, () -> 42))
                    .isEqualTo(42);
        }

        assertThat(first.availablePermits()).isEqualTo(1);
        assertThat(second.availablePermits()).isEqualTo(1);
    }

    @Test
    void reservationCanTransferBetweenThreads()
            throws Exception {

        var capacity = new ExtractionCapacity(1);

        try (var reservation =
                     capacity.tryReserve().orElseThrow();
             var executor = Executors.newSingleThreadExecutor()) {

            long reservingThread = Thread.currentThread().threadId();

            var future = executor.submit(() ->
                    reservation.execute(
                            capacity,
                            () -> Thread.currentThread().threadId()));

            assertThat(future.get(5, TimeUnit.SECONDS))
                    .isNotEqualTo(reservingThread);
        }

        assertThat(capacity.availablePermits()).isEqualTo(1);
    }

    @Test
    void contentionNeverExceedsConfiguredCapacity()
            throws Exception {

        int workers = 16;
        int limit = 2;
        int rounds = 100;

        var capacity = new ExtractionCapacity(limit);

        var active = new AtomicInteger();
        var peak = new AtomicInteger();
        var accepted = new AtomicInteger();
        var rejected = new AtomicInteger();

        var start = new CyclicBarrier(workers);
        var reserved = new CyclicBarrier(workers);
        var finished = new CyclicBarrier(workers);

        try (var executor =
                     Executors.newFixedThreadPool(workers)) {

            var futures = new ArrayList<Future<?>>();

            for (int i = 0; i < workers; i++) {

                futures.add(executor.submit(() -> {

                    for (int round = 0; round < rounds; round++) {

                        start.await(5, TimeUnit.SECONDS);

                        var candidate = capacity.tryReserve();

                        if (candidate.isPresent()) {

                            try (var reservation = candidate.get()) {

                                accepted.incrementAndGet();

                                reserved.await(5, TimeUnit.SECONDS);

                                reservation.execute(capacity, () -> {

                                    int count = active.incrementAndGet();

                                    peak.accumulateAndGet(
                                            count, Math::max);

                                    try {
                                        assertThat(count)
                                                .isLessThanOrEqualTo(limit);

                                        Thread.yield();

                                        return null;

                                    } finally {
                                        active.decrementAndGet();
                                    }
                                });
                            }

                        } else {

                            rejected.incrementAndGet();

                            reserved.await(5, TimeUnit.SECONDS);
                        }

                        finished.await(5, TimeUnit.SECONDS);
                    }

                    return null;
                }));
            }

            for (var future : futures) {
                future.get(15, TimeUnit.SECONDS);
            }
        }

        assertThat(active.get()).isZero();

        assertThat(peak.get())
                .isBetween(1, limit);

        assertThat(accepted.get())
                .isEqualTo(rounds * limit);

        assertThat(rejected.get())
                .isEqualTo(rounds * (workers - limit));

        assertThat(capacity.availablePermits())
                .isEqualTo(limit);

        System.out.printf(
                "CAPACITY_CONTENTION workers=%d rounds=%d "
                + "accepted=%d rejected=%d peak=%d available=%d%n",
                workers, rounds,
                accepted.get(), rejected.get(),
                peak.get(), capacity.availablePermits());
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("Latch timed out");
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError(failure);
        }
    }
}