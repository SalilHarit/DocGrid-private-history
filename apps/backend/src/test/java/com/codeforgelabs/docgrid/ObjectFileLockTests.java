package com.codeforgelabs.docgrid;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.codeforgelabs.docgrid.storage.ObjectFileLock;

class ObjectFileLockTests {

    @TempDir
    Path storageRoot;

    @Test
    void sameObjectCannotBeLockedConcurrently() throws Exception {
        ObjectFileLock locks = new ObjectFileLock(storageRoot);
        UUID objectId = UUID.randomUUID();

        CountDownLatch attempting = new CountDownLatch(1);
        CountDownLatch acquired = new CountDownLatch(1);

        try (var executor = Executors.newSingleThreadExecutor()) {
            var first = locks.acquire(objectId);

            boolean released = false;

            try {
                var second = executor.submit(() -> {
                    attempting.countDown();

                    try (var ignored = locks.acquire(objectId)) {
                        acquired.countDown();
                    }

                    return null;
                });

                assertThat(attempting.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(acquired.await(200, TimeUnit.MILLISECONDS)).isFalse();

                first.close();
                released = true;

                assertThat(acquired.await(5, TimeUnit.SECONDS)).isTrue();
                second.get(5, TimeUnit.SECONDS);
            } finally {
                if (!released) {
                    first.close();
                }
            }
        }
    }

    @Test
    void differentObjectsCanBeLockedConcurrently() throws Exception {
        ObjectFileLock locks = new ObjectFileLock(storageRoot);
        UUID firstObject = UUID.randomUUID();
        UUID secondObject = UUID.randomUUID();

        try (var first = locks.acquire(firstObject);
             var executor = Executors.newSingleThreadExecutor()) {

            var second = executor.submit(() -> {
                try (var ignored = locks.acquire(secondObject)) {
                    return true;
                }
            });

            assertThat(second.get(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void lockIsReleasedWhenProtectedOperationThrows() throws Exception {
        ObjectFileLock locks = new ObjectFileLock(storageRoot);
        UUID objectId = UUID.randomUUID();

        try {
            try (var ignored = locks.acquire(objectId)) {
                throw new IllegalStateException("simulated failure");
            }
        } catch (IllegalStateException expected) {
            assertThat(expected).hasMessage("simulated failure");
        }

        try (var reacquired = locks.acquire(objectId)) {
            assertThat(reacquired).isNotNull();
        }
    }

    @Test
    void closingHeldLockTwiceIsSafe() throws Exception {
        ObjectFileLock locks = new ObjectFileLock(storageRoot);
        UUID objectId = UUID.randomUUID();

        var first = locks.acquire(objectId);
        first.close();
        first.close();

        try (var second = locks.acquire(objectId)) {
            assertThat(second).isNotNull();
        }
    }
}