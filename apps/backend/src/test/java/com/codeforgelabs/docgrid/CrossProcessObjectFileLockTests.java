package com.codeforgelabs.docgrid;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import com.codeforgelabs.docgrid.storage.ObjectFileLock;

class CrossProcessObjectFileLockTests {

    @TempDir
    Path temp;

    private final List<Child> children = new ArrayList<>();

    private record Child(Process process, Path signals, Path log) {}

    @Test
    @Timeout(60)
    void sameObjectIsExclusiveAcrossProcessesUntilNormalRelease()
            throws Exception {

        UUID objectId = UUID.randomUUID();

        Child holder = launch("holder", "hold", objectId);
        awaitMarker(holder, "acquired");

        Child contender = launch("contender", "contend", objectId);
        awaitMarker(contender, "contended");

        assertBlocked(contender);

        // A different object must remain independently accessible.
        Child independent = launch(
                "independent", "acquire", UUID.randomUUID());

        awaitMarker(independent, "acquired");
        expectSuccess(independent);

        assertBlocked(contender);

        Files.createFile(holder.signals().resolve("release"));

        expectSuccess(holder);

        awaitMarker(contender, "acquired");
        expectSuccess(contender);

        System.out.println("RESULT=CROSS_PROCESS_NORMAL_RELEASE_VERIFIED");
    }

    @Test
    @Timeout(60)
    void forcedTerminationReleasesOperatingSystemLock()
            throws Exception {

        UUID objectId = UUID.randomUUID();

        Child holder = launch("holder", "hold", objectId);
        awaitMarker(holder, "acquired");

        Child contender = launch("contender", "contend", objectId);
        awaitMarker(contender, "contended");

        assertBlocked(contender);

        holder.process().destroyForcibly();

        assertThat(holder.process().waitFor(10, TimeUnit.SECONDS))
                .as("Holder process terminated")
                .isTrue();

        awaitMarker(contender, "acquired");
        expectSuccess(contender);

        System.out.println("RESULT=CROSS_PROCESS_CRASH_RELEASE_VERIFIED");
    }

    private Child launch(String name, String mode, UUID objectId)
            throws Exception {

        Path signals = temp.resolve(name);
        Files.createDirectories(signals);

        Path storage = temp.resolve("storage");
        Files.createDirectories(storage);

        String java = Path.of(
                System.getProperty("java.home"),
                "bin",
                System.getProperty("os.name").startsWith("Windows")
                        ? "java.exe" : "java").toString();

        String classpath = String.join(
                File.pathSeparator,
                Path.of(ObjectFileLockProbe.class
                        .getProtectionDomain()
                        .getCodeSource()
                        .getLocation().toURI()).toString(),
                Path.of(ObjectFileLock.class
                        .getProtectionDomain()
                        .getCodeSource()
                        .getLocation().toURI()).toString());

        Path log = signals.resolve("child.log");

        Process process = new ProcessBuilder(
                java,
                "-cp",
                classpath,
                ObjectFileLockProbe.class.getName(),
                mode,
                storage.toAbsolutePath().toString(),
                objectId.toString(),
                signals.toAbsolutePath().toString())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start();

        Child child = new Child(process, signals, log);

        children.add(child);

        return child;
    }

    private static void assertBlocked(Child child)
            throws Exception {

        assertThat(child.process().waitFor(
                300, TimeUnit.MILLISECONDS))
                .as("Contender must remain blocked")
                .isFalse();

        assertThat(child.signals().resolve("acquired"))
                .doesNotExist();
    }

    private static void awaitMarker(Child child, String marker)
            throws Exception {

        Path target = child.signals().resolve(marker);

        long deadline = System.nanoTime()
                + Duration.ofSeconds(10).toNanos();

        while (System.nanoTime() < deadline) {

            if (Files.exists(target)) {
                return;
            }

            if (!child.process().isAlive()) {
                break;
            }

            Thread.sleep(20);
        }

        assertThat(target)
                .as("Missing marker %s; child log: %s",
                        marker, Files.readString(child.log()))
                .exists();
    }

    private static void expectSuccess(Child child)
            throws Exception {

        assertThat(child.process().waitFor(
                10, TimeUnit.SECONDS))
                .as("Child did not exit")
                .isTrue();

        assertThat(child.process().exitValue())
                .as(Files.readString(child.log()))
                .isZero();
    }

    @AfterEach
    void stopChildren() throws Exception {

        for (Child child : children) {
            if (child.process().isAlive()) {
                child.process().destroyForcibly();
            }
        }

        for (Child child : children) {
            assertThat(child.process().waitFor(
                    10, TimeUnit.SECONDS)).isTrue();
        }
    }
}

/**
 * Runs in a separate JVM with no Spring context or database.
 */
class ObjectFileLockProbe {

    public static void main(String[] args) throws Exception {

        String mode = args[0];
        Path storage = Path.of(args[1]);
        UUID objectId = UUID.fromString(args[2]);
        Path signals = Path.of(args[3]);

        ObjectFileLock locks = new ObjectFileLock(storage);

        if ("contend".equals(mode)) {

            Path lockPath = storage.resolve(".locks")
                    .resolve(objectId + ".lock");

            try (var channel = FileChannel.open(
                    lockPath, StandardOpenOption.WRITE)) {

                try (var observed = channel.tryLock()) {

                    if (observed != null) {
                        throw new IllegalStateException(
                                "OS allowed overlapping ownership");
                    }
                }
            }

            Files.createFile(signals.resolve("contended"));
        }

        try (var ignored = locks.acquire(objectId)) {

            Files.createFile(signals.resolve("acquired"));

            if ("hold".equals(mode)) {

                long deadline = System.nanoTime()
                        + Duration.ofSeconds(45).toNanos();

                while (!Files.exists(signals.resolve("release"))) {

                    if (System.nanoTime() >= deadline) {
                        throw new IllegalStateException(
                                "Holder release timed out");
                    }

                    Thread.sleep(20);
                }
            }
        }
    }
}