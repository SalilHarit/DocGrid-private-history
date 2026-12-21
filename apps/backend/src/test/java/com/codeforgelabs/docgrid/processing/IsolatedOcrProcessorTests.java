package com.codeforgelabs.docgrid.processing;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IsolatedOcrProcessorTests {
    @TempDir Path root;

    private IsolatedOcrProcessor processor(String mode, java.util.function.BooleanSupplier cancelled) throws Exception {
        String binary = System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win")
                ? "java.exe" : "java";
        Path java = Path.of(System.getProperty("java.home"), "bin", binary);
        String classpath = Path.of(FakeChild.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        return new IsolatedOcrProcessor(root.resolve("unused"), cancelled, root,
                List.of(java.toString(), "-Xmx256m", "-Dtest.mode=" + mode,
                        "-cp", classpath, FakeChild.class.getName()));
    }

    private Path input() throws Exception {
        return Files.writeString(root.resolve("input.pdf"), "fixture");
    }

    private void assertClean() throws Exception {
        try (var paths = Files.list(root)) {
            assertThat(paths.noneMatch(p -> p.getFileName().toString().startsWith("docgrid-ocr-attempt-"))).isTrue();
        }
    }

    private static DocumentProcessor.Limits limits(int bytes, Duration timeout) {
        return new DocumentProcessor.Limits(20, bytes, timeout);
    }

    @Test void externalChildReturnsBoundedTextAndSanitizedEnvironment() throws Exception {
        var result = processor("success", () -> false).process(input(), limits(1024, Duration.ofSeconds(10)));
        assertThat(result.outcome()).isEqualTo(DocumentProcessor.Outcome.EXTRACTED);
        assertThat(result.text()).isEqualTo("external child verified");
        assertClean();
    }

    @Test void mapsChildPolicyExit() throws Exception {
        Path file = input();
        assertThatThrownBy(() -> processor("policy", () -> false).process(file, limits(1024, Duration.ofSeconds(10))))
                .isInstanceOf(DocumentProcessor.PolicyExceeded.class);
        assertClean();
    }

    @Test void mapsChildInvalidPdfExit() throws Exception {
        Path file = input();
        assertThatThrownBy(() -> processor("invalid", () -> false).process(file, limits(1024, Duration.ofSeconds(10))))
                .isInstanceOf(DocumentProcessor.InvalidPdf.class);
        assertClean();
    }

    @Test void rejectsOversizedResultEvenIfChildExitsSuccessfully() throws Exception {
        Path file = input();
        assertThatThrownBy(() -> processor("oversize", () -> false).process(file, limits(32, Duration.ofSeconds(10))))
                .isInstanceOf(DocumentProcessor.PolicyExceeded.class);
        assertClean();
    }

    @Test void hardDeadlineStopsHungChild() throws Exception {
        Path file = input();
        var processor = processor("tree", () -> false);
        long started = System.nanoTime();
        assertThatThrownBy(() -> processor.process(file, limits(1024, Duration.ofSeconds(4))))
                .isInstanceOf(DocumentProcessor.PolicyExceeded.class);
        assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started)).isLessThan(10);
        long child = Long.parseLong(Files.readString(root.resolve("child.pid")));
        long grandchild = Long.parseLong(Files.readString(root.resolve("grandchild.pid")));
        assertThat(ProcessHandle.of(child).map(ProcessHandle::isAlive).orElse(false)).isFalse();
        assertThat(ProcessHandle.of(grandchild).map(ProcessHandle::isAlive).orElse(false)).isFalse();
        assertClean();
    }

    @Test void cancellationStopsHungChild() throws Exception {
        Path file = input();
        Path started = root.resolve("child.pid");
        var processor = processor("hang", () -> {
            try { return Files.size(started) > 0; }
            catch (java.io.IOException missing) { return false; }
        });
        assertThatThrownBy(() -> processor.process(file, limits(1024, Duration.ofSeconds(10))))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("cancelled");
        long pid = Long.parseLong(Files.readString(started));
        assertThat(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)).isFalse();
        assertClean();
    }

    public static final class FakeChild {
        public static void main(String[] args) throws Exception {
            String mode = System.getProperty("test.mode");
            Path work = Path.of(args[1]);
            switch (mode) {
                case "policy": System.exit(10); break;
                case "invalid": System.exit(11); break;
                case "hang":
                    Files.writeString(Path.of(args[0]).resolveSibling("child.pid"),
                            Long.toString(ProcessHandle.current().pid()));
                    Thread.sleep(60_000); break;
                case "tree":
                    String javaName = System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT)
                            .contains("win") ? "java.exe" : "java";
                    Process grandchild = new ProcessBuilder(
                            Path.of(System.getProperty("java.home"), "bin", javaName).toString(),
                            "-cp", System.getProperty("java.class.path"), SleepingGrandchild.class.getName())
                            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                            .redirectError(ProcessBuilder.Redirect.DISCARD).start();
                    Files.writeString(Path.of(args[0]).resolveSibling("child.pid"),
                            Long.toString(ProcessHandle.current().pid()));
                    Files.writeString(Path.of(args[0]).resolveSibling("grandchild.pid"),
                            Long.toString(grandchild.pid()));
                    Thread.sleep(60_000); break;
                case "oversize": Files.writeString(work.resolve("result.utf8"), "x".repeat(100)); break;
                default:
                    if (System.getenv().keySet().stream().anyMatch(k -> k.startsWith("DOCGRID_")))
                        System.exit(13);
                    Files.writeString(work.resolve("result.utf8"), "external child verified");
            }
        }
    }
    public static final class SleepingGrandchild {
        public static void main(String[] args) throws Exception { Thread.sleep(60_000); }
    }
}
