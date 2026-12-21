package com.codeforgelabs.docgrid;

import static org.assertj.core.api.Assertions.assertThat;

import com.codeforgelabs.docgrid.storage.LocalUploadStorage;
import com.sun.management.ThreadMXBean;
import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalUploadStorageTests {
    private static final int MIB = 1024 * 1024;

    @Test
    void stagingAllocationsStayBoundedAsTheFileGrows(@TempDir Path root) throws IOException {
        var storage = new LocalUploadStorage(root.toString());
        var allocations = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        assertThat(allocations.isThreadAllocatedMemoryEnabled()).isTrue();
        stageAndMeasure(storage, allocations, MIB);

        long small = stageAndMeasure(storage, allocations, MIB);
        long large = stageAndMeasure(storage, allocations, 32 * MIB);

        assertThat(large).as("staging thread allocations for 32 MiB").isLessThan(small + MIB);
        try (var files = Files.list(root)) {
            assertThat(files.toList()).isEmpty();
        }
    }

    @Test
    void existingStagingArtifactCannotBeOverwritten(@TempDir Path root)
            throws Exception {

        var storage = new LocalUploadStorage(root.toString());
        var objectId = java.util.UUID.randomUUID();

        Path existing = root.resolve(
                ".upload-" + objectId + ".part");

        Files.writeString(existing, "existing-artifact");

        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                storage.prepareNewObject(objectId))
                .isInstanceOf(java.nio.file.FileAlreadyExistsException.class);

        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                storage.stage(
                        new RepeatedBytes(1024), MIB, objectId))
                .isInstanceOf(java.nio.file.FileAlreadyExistsException.class);

        assertThat(Files.readString(existing))
                .isEqualTo("existing-artifact");
    }

    @Test
    void stagingRecoveryRejectsDirectoryAtExpectedFilePath(
            @TempDir Path root) throws Exception {

        var storage = new LocalUploadStorage(root.toString());
        var objectId = java.util.UUID.randomUUID();

        Path unexpected = root.resolve(
                ".upload-" + objectId + ".part");

        Files.createDirectory(unexpected);

        Path retained = unexpected.resolve("retain.txt");
        Files.writeString(retained, "retain-for-review");

        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                storage.deleteStagedForRecovery(objectId))
                .isInstanceOf(IOException.class);

        assertThat(Files.readString(retained))
                .isEqualTo("retain-for-review");
    }

    private long stageAndMeasure(LocalUploadStorage storage, ThreadMXBean allocations, int size) throws IOException {
        long before = allocations.getCurrentThreadAllocatedBytes();
        try (var staged = storage.stage(new RepeatedBytes(size), 50L * MIB, java.util.UUID.randomUUID())) {
            long allocated = allocations.getCurrentThreadAllocatedBytes() - before;
            assertThat(staged.size()).isEqualTo(size);
            assertThat(Files.size(staged.path())).isEqualTo(size);
            return allocated;
        }
    }

    private static final class RepeatedBytes extends InputStream {
        private int remaining;

        RepeatedBytes(int size) {
            remaining = size;
        }

        @Override
        public int read() {
            if (remaining == 0) {
                return -1;
            }
            remaining--;
            return 42;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) {
            if (length == 0) {
                return 0;
            }
            if (remaining == 0) {
                return -1;
            }
            int count = Math.min(length, remaining);
            Arrays.fill(bytes, offset, offset + count, (byte) 42);
            remaining -= count;
            return count;
        }
    }

    @Test
    void stagingContractPreservesPromotedBytesAfterClose(
            @TempDir Path root) throws Exception {

        com.codeforgelabs.docgrid.storage.UploadStagingStorage storage =
                new LocalUploadStorage(root.toString());

        var objectId = java.util.UUID.randomUUID();

        byte[] payload = "staging-contract-fixture".getBytes(
                java.nio.charset.StandardCharsets.UTF_8);

        storage.prepareNewObject(objectId);

        try (var staged = storage.stage(
                new java.io.ByteArrayInputStream(payload),
                MIB,
                objectId)) {

            assertThat(staged.size()).isEqualTo(payload.length);

            assertThat(staged.digest()).isEqualTo(
                    java.security.MessageDigest
                            .getInstance("SHA-256")
                            .digest(payload));

            assertThat(storage.promote(staged, objectId))
                    .isEqualTo(objectId + "/original.pdf");
        }

        assertThat(Files.readAllBytes(
                root.resolve(objectId.toString())
                        .resolve("original.pdf")))
                .isEqualTo(payload);

        assertThat(Files.exists(
                root.resolve(".upload-" + objectId + ".part")))
                .isFalse();
    }

    @Test
    void promotionRejectsAnotherObjectsStagingHandle(
            @TempDir Path root) throws Exception {

        com.codeforgelabs.docgrid.storage.UploadStagingStorage storage =
                new LocalUploadStorage(root.toString());

        var first = java.util.UUID.randomUUID();
        var second = java.util.UUID.randomUUID();

        storage.prepareNewObject(first);
        storage.prepareNewObject(second);

        try (var staged = storage.stage(
                new RepeatedBytes(1024), MIB, first)) {

            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    storage.promote(staged, second))
                    .isInstanceOf(IOException.class);

            assertThat(Files.exists(staged.path())).isTrue();

            assertThat(Files.exists(
                    root.resolve(second.toString())))
                    .isFalse();

            assertThat(storage.promote(staged, first))
                    .isEqualTo(first + "/original.pdf");
        }
    }

    @Test
    void recoveryContractIsIdempotentAndObjectScoped(
            @TempDir Path root) throws Exception {

        com.codeforgelabs.docgrid.storage.UploadRecoveryStorage recovery =
                new LocalUploadStorage(root.toString());

        var target = java.util.UUID.randomUUID();
        var unrelated = java.util.UUID.randomUUID();

        Path targetStage =
                root.resolve(".upload-" + target + ".part");

        Path unrelatedStage =
                root.resolve(".upload-" + unrelated + ".part");

        Path targetOriginal = Files.createDirectory(
                root.resolve(target.toString()))
                .resolve("original.pdf");

        Path unrelatedOriginal = Files.createDirectory(
                root.resolve(unrelated.toString()))
                .resolve("original.pdf");

        Files.writeString(targetStage, "target-stage");
        Files.writeString(targetOriginal, "target-original");

        Files.writeString(unrelatedStage, "unrelated-stage");
        Files.writeString(unrelatedOriginal, "unrelated-original");

        for (int attempt = 0; attempt < 2; attempt++) {

            recovery.deleteStagedForRecovery(target);
            recovery.deleteOriginalForRecovery(target);

            assertThat(Files.exists(targetStage)).isFalse();
            assertThat(Files.exists(targetOriginal)).isFalse();

            assertThat(Files.exists(
                    root.resolve(target.toString())))
                    .isFalse();

            assertThat(Files.readString(unrelatedStage))
                    .isEqualTo("unrelated-stage");

            assertThat(Files.readString(unrelatedOriginal))
                    .isEqualTo("unrelated-original");
        }
    }
}
