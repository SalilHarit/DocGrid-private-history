package com.codeforgelabs.docgrid.processing;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;

/** Private, per-attempt process protocol. Parent owns deadlines and workspace cleanup. */
public final class OcrChildMain {
    public static final int POLICY_EXCEEDED = 10;
    public static final int INVALID_PDF = 11;
    public static final int IO_FAILURE = 12;
    public static final int INTERNAL_FAILURE = 13;
    public static final String RESULT_FILE = "result.utf8";

    private OcrChildMain() {}

    public static void main(String[] args) {
        // The external protocol includes the immediate parent PID.
        if (args.length != 7) System.exit(INTERNAL_FAILURE);
        final long expectedParent;
        try { expectedParent = Long.parseLong(args[6]); }
        catch (NumberFormatException invalid) { System.exit(INTERNAL_FAILURE); return; }
        var parent = ProcessHandle.current().parent()
                .filter(handle -> handle.pid() == expectedParent && handle.isAlive());
        if (parent.isEmpty()) System.exit(INTERNAL_FAILURE);
        parent.orElseThrow().onExit().thenRun(() -> {
            // Best-effort containment if the worker is forcibly killed.
            ProcessHandle.current().descendants().forEach(ProcessHandle::destroyForcibly);
            Runtime.getRuntime().halt(INTERNAL_FAILURE);
        });
        if (!parent.orElseThrow().isAlive()) System.exit(INTERNAL_FAILURE);
        System.exit(run(java.util.Arrays.copyOf(args, 6)));
    }

    static int run(String[] args) {
        if (args.length != 6) return INTERNAL_FAILURE;
        try {
            Path input = Path.of(args[0]).toAbsolutePath().normalize();
            Path scratch = Path.of(args[1]).toAbsolutePath().normalize();
            Path executable = Path.of(args[2]).toAbsolutePath().normalize();
            if (!Files.isDirectory(scratch) || !Files.isRegularFile(executable))
                return IO_FAILURE;
            var limits = new DocumentProcessor.Limits(
                    Integer.parseInt(args[3]), Integer.parseInt(args[4]),
                    Duration.ofMillis(Long.parseLong(args[5])));
            var result = new OcrPdfProcessor(executable, scratch).process(input, limits);
            Files.writeString(scratch.resolve(RESULT_FILE), result.text(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            return 0;
        } catch (DocumentProcessor.PolicyExceeded failure) {
            return POLICY_EXCEEDED;
        } catch (DocumentProcessor.InvalidPdf failure) {
            return INVALID_PDF;
        } catch (IOException failure) {
            return IO_FAILURE;
        } catch (RuntimeException failure) {
            return INTERNAL_FAILURE;
        }
    }
}
