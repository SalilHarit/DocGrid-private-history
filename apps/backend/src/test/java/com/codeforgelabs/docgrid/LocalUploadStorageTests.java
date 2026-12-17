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

    private long stageAndMeasure(LocalUploadStorage storage, ThreadMXBean allocations, int size) throws IOException {
        long before = allocations.getCurrentThreadAllocatedBytes();
        try (var staged = storage.stage(new RepeatedBytes(size), 50L * MIB)) {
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
}
