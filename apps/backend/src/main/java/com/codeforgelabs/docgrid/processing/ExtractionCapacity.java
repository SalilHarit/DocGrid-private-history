package com.codeforgelabs.docgrid.processing;

import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicReference;

public final class ExtractionCapacity {

    private final Semaphore permits;
    private final int limit;

    public ExtractionCapacity(int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException(
                    "Extraction capacity must be positive");
        }

        this.limit = limit;
        this.permits = new Semaphore(limit);
    }

    public Optional<Reservation> tryReserve() {
        if (!permits.tryAcquire()) {
            return Optional.empty();
        }

        return Optional.of(new Reservation(this));
    }

    public int limit() {
        return limit;
    }

    public int availablePermits() {
        return permits.availablePermits();
    }

    private enum State {
        RESERVED,
        EXECUTING,
        CLOSED
    }

    public static final class Reservation
            implements AutoCloseable {

        private final ExtractionCapacity owner;

        private final AtomicReference<State> state =
                new AtomicReference<>(State.RESERVED);

        private Reservation(ExtractionCapacity owner) {
            this.owner = owner;
        }

        public <T> T execute(
                ExtractionCapacity expectedOwner,
                java.util.function.Supplier<T> operation) {

            java.util.Objects.requireNonNull(operation);

            if (owner != expectedOwner) {
                throw new IllegalArgumentException(
                        "Reservation belongs to another capacity");
            }

            if (!state.compareAndSet(
                    State.RESERVED, State.EXECUTING)) {
                throw new IllegalStateException(
                        "Reservation is not available");
            }

            try {
                return operation.get();
            } finally {
                state.set(State.CLOSED);
                owner.permits.release();
            }
        }

        @Override
        public void close() {
            if (state.compareAndSet(
                    State.RESERVED, State.CLOSED)) {
                owner.permits.release();
            }
        }
    }
}