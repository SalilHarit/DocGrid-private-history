package com.codeforgelabs.docgrid.storage;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

public final class ObjectFileLock {

    private static final ConcurrentHashMap<Path, ReentrantLock> JVM_LOCKS =
            new ConcurrentHashMap<>();

    private final Path lockDirectory;

    public ObjectFileLock(Path storageRoot) {
        this.lockDirectory = storageRoot.toAbsolutePath()
                .normalize()
                .resolve(".locks");
    }

    public HeldLock acquire(UUID objectId) throws IOException {
        Path lockPath = lockDirectory.resolve(objectId + ".lock");
        ReentrantLock jvmLock = JVM_LOCKS.computeIfAbsent(
                lockPath, ignored -> new ReentrantLock());

        jvmLock.lock();
        FileChannel channel = null;

        try {
            Files.createDirectories(lockDirectory);

            if (!Files.isDirectory(lockDirectory, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Object lock directory is unavailable");
            }

            channel = FileChannel.open(
                    lockPath,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE);

            FileLock fileLock = channel.lock();

            return new HeldLock(jvmLock, channel, fileLock);
        } catch (IOException | RuntimeException failure) {
            if (channel != null) {
                try {
                    channel.close();
                } catch (IOException closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
            }
            jvmLock.unlock();
            throw failure;
        }
    }

    public static final class HeldLock implements AutoCloseable {
        private final ReentrantLock jvmLock;
        private final FileChannel channel;
        private final FileLock fileLock;

        private HeldLock(
                ReentrantLock jvmLock,
                FileChannel channel,
                FileLock fileLock) {
            this.jvmLock = jvmLock;
            this.channel = channel;
            this.fileLock = fileLock;
        }

        private boolean closed;

        @Override
        public void close() throws IOException {
            if (closed) {
                return;
            }

            closed = true;

            try {
                fileLock.release();
            } finally {
                try {
                    channel.close();
                } finally {
                    jvmLock.unlock();
                }
            }
        }
    }
}
