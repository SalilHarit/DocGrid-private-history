package com.codeforgelabs.docgrid.processing;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Parent-side adapter. Only the child JVM loads documents with PDFBox. */
public final class IsolatedOcrProcessor implements DocumentProcessor {
    private final Path tesseract;
    private final BooleanSupplier cancelled;
    private final Path scratchRoot;
    private final List<String> launch;

    public IsolatedOcrProcessor(Path tesseract, BooleanSupplier cancelled) {
        this(tesseract, cancelled, Path.of(System.getProperty("java.io.tmpdir")),
                List.of(javaExecutable().toString(), "-Xmx256m", "-Djava.awt.headless=true",
                        "-cp", absoluteClasspath(), OcrChildMain.class.getName()));
    }

    IsolatedOcrProcessor(Path tesseract, BooleanSupplier cancelled, Path scratchRoot, List<String> launch) {
        this.tesseract = Objects.requireNonNull(tesseract).toAbsolutePath().normalize();
        this.cancelled = Objects.requireNonNull(cancelled);
        this.scratchRoot = Objects.requireNonNull(scratchRoot).toAbsolutePath().normalize();
        this.launch = List.copyOf(launch);
    }

    private static Path javaExecutable() {
        String binary = System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT)
                .contains("win") ? "java.exe" : "java";
        return Path.of(System.getProperty("java.home"), "bin", binary).toAbsolutePath();
    }

    private static String absoluteClasspath() {
        String separator = java.io.File.pathSeparator;
        return java.util.Arrays.stream(System.getProperty("java.class.path").split(Pattern.quote(separator), -1))
                .map(entry -> Path.of(entry.isEmpty() ? "." : entry).toAbsolutePath().normalize().toString())
                .collect(Collectors.joining(separator));
    }

    @Override
    public Result process(Path file, Limits limits) throws IOException {
        if (limits.maxPages() > OcrPdfProcessor.MAX_PAGES
                || limits.maxTextBytes() > OcrPdfProcessor.MAX_TEXT_BYTES
                || limits.timeout().compareTo(Duration.ofMillis(OcrPdfProcessor.MAX_TIMEOUT_MS)) > 0)
            throw new PolicyExceeded("OCR limits exceed configured policy");
        if (Files.size(file) > OcrPdfProcessor.MAX_INPUT_BYTES)
            throw new PolicyExceeded("OCR input too large");

        long started = System.nanoTime();
        long budget = limits.timeout().toNanos();
        checkActive(started, budget);
        Path work = Files.createTempDirectory(scratchRoot, "docgrid-ocr-attempt-");
        Process process = null;
        Set<ProcessHandle> observed = new HashSet<>();
        try {
            // Insert the private temp directory before the classpath/main arguments.
            var command = new ArrayList<>(launch);
            command.add(1, "-Djava.io.tmpdir=" + work);
            command.add(file.toAbsolutePath().normalize().toString());
            command.add(work.toString());
            command.add(tesseract.toString());
            command.add(Integer.toString(limits.maxPages()));
            command.add(Integer.toString(limits.maxTextBytes()));
            command.add(Long.toString(Math.max(1, limits.timeout().toMillis())));
            command.add(Long.toString(ProcessHandle.current().pid()));
            var builder = new ProcessBuilder(command);
            builder.directory(work.toFile());
            builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            builder.redirectError(ProcessBuilder.Redirect.DISCARD);
            var env = builder.environment();
            env.clear();
            for (String name : List.of("SystemRoot", "WINDIR")) {
                String value = System.getenv(name);
                if (value != null) env.put(name, value);
            }
            env.put("TEMP", work.toString());
            env.put("TMP", work.toString());
            env.put("TMPDIR", work.toString());
            checkActive(started, budget);
            process = builder.start();
            process.getOutputStream().close();
            while (true) {
                process.descendants().forEach(observed::add);
                checkActive(started, budget);
                long remaining = budget - (System.nanoTime() - started);
                if (remaining <= 0) throw new PolicyExceeded("OCR child deadline exceeded");
                if (process.waitFor(Math.min(TimeUnit.MILLISECONDS.toNanos(50), remaining),
                        TimeUnit.NANOSECONDS)) break;
            }
            checkActive(started, budget);
            switch (process.exitValue()) {
                case 0: break;
                case OcrChildMain.POLICY_EXCEEDED: throw new PolicyExceeded("OCR child exceeded processing policy");
                case OcrChildMain.INVALID_PDF: throw new InvalidPdf("OCR child rejected PDF");
                default: throw new IOException("OCR child failed");
            }
            Path result = work.resolve(OcrChildMain.RESULT_FILE);
            if (!Files.isRegularFile(result, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("OCR child result missing");
            byte[] bytes;
            try (InputStream input = Files.newInputStream(result, LinkOption.NOFOLLOW_LINKS)) {
                bytes = input.readNBytes(limits.maxTextBytes() + 1);
            }
            if (bytes.length > limits.maxTextBytes()) throw new PolicyExceeded("OCR child output too large");
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            checkActive(started, budget);
            return text.isBlank() ? new Result(Outcome.OCR_REQUIRED, "")
                    : new Result(Outcome.EXTRACTED, text);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IOException("OCR child interrupted", failure);
        } finally {
            stopTree(process, observed);
            deleteWorkDirectory(work);
        }
    }

    private void checkActive(long started, long budget) throws IOException {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean())
            throw new IOException("OCR execution cancelled or lease lost");
        if (System.nanoTime() - started >= budget)
            throw new PolicyExceeded("OCR child deadline exceeded");
    }

    private static void stopTree(Process process, Set<ProcessHandle> observed) {
        if (process == null) return;
        // Stop new child creation first; retain observed handles across parent exit.
        process.descendants().forEach(observed::add);
        if (process.isAlive()) process.destroyForcibly();
        observed.forEach(handle -> {
            if (handle.isAlive()) handle.destroyForcibly();
        });
        long started = System.nanoTime();
        boolean interrupted = Thread.interrupted();
        try {
            while (process.isAlive() || observed.stream().anyMatch(ProcessHandle::isAlive)) {
                if (System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(2)) {
                    System.err.println("OCR process cleanup incomplete");
                    break;
                }
                try { Thread.sleep(20); }
                catch (InterruptedException failure) { interrupted = true; }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private static void deleteWorkDirectory(Path work) {
        long started = System.nanoTime();
        boolean interrupted = Thread.interrupted();

        try {
            while (true) {
                try {
                    if (Files.notExists(work)) return;

                    List<Path> entries;
                    try (var paths = Files.walk(work)) {
                        entries = paths.sorted(
                                java.util.Comparator.reverseOrder()).toList();
                    }

                    // Close traversal handles before deleting directories.
                    for (Path entry : entries) {
                        Files.deleteIfExists(entry);
                    }

                    return;
                } catch (IOException failure) {
                    if (System.nanoTime() - started >=
                            TimeUnit.SECONDS.toNanos(2)) {
                        System.err.println(
                                "OCR attempt cleanup incomplete: "
                                + failure.getClass().getSimpleName());
                        return;
                    }

                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException interruption) {
                        interrupted = true;
                    }
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
