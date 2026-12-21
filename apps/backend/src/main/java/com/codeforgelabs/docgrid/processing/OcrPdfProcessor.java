package com.codeforgelabs.docgrid.processing;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.imageio.ImageIO;

import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.io.RandomAccessReadBufferedFile;
import org.apache.pdfbox.pdfparser.PDFParser;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;

/** Runs inside the isolated OCR child JVM, never in the coordinator. */
public final class OcrPdfProcessor implements DocumentProcessor {
    static final int DPI = 200;
    static final long MAX_PIXELS = 16_000_000L;
    static final int MAX_PAGES = 20;
    static final int MAX_TEXT_BYTES = 1_048_576;
    static final long MAX_INPUT_BYTES = 50L * 1024 * 1024;
    static final long MAX_TIMEOUT_MS = 60_000;

    private final PageRecognizer recognizer;

    public OcrPdfProcessor(Path executable, Path scratch) {
        this(new TesseractRecognizer(executable, scratch));
    }

    OcrPdfProcessor(PageRecognizer recognizer) {
        this.recognizer = java.util.Objects.requireNonNull(recognizer);
    }

    @FunctionalInterface
    interface PageRecognizer {
        String recognize(BufferedImage image, int maxBytes, Deadline deadline) throws IOException;
    }

    @Override
    public Result process(Path file, Limits limits) throws IOException {
        if (limits.maxPages() > MAX_PAGES || limits.maxTextBytes() > MAX_TEXT_BYTES
                || limits.timeout().compareTo(java.time.Duration.ofMillis(MAX_TIMEOUT_MS)) > 0) {
            throw new PolicyExceeded("OCR limits exceed configured policy");
        }
        var deadline = new Deadline(System.nanoTime(), limits.timeout().toNanos());
        deadline.check();
        long size = Files.size(file);
        if (size < 1) throw new InvalidPdf("Empty PDF");
        if (size > MAX_INPUT_BYTES) throw new PolicyExceeded("OCR input too large");

        try (var source = new RandomAccessReadBufferedFile(file)) {
            var parser = new PDFParser(source, "", null, null,
                    IOUtils.createTempFileOnlyStreamCache());
            try (var document = parser.parse(false)) {
                deadline.check();
                if (document.isEncrypted()) throw new InvalidPdf("Encrypted PDF");
                int pages = document.getNumberOfPages();
                if (pages < 1) throw new InvalidPdf("PDF has no pages");
                if (pages > limits.maxPages()) throw new PolicyExceeded("OCR page limit exceeded");

                var renderer = new PDFRenderer(document);
                var result = new BoundedBytes(limits.maxTextBytes(), deadline);
                for (int i = 0; i < pages; i++) {
                    deadline.check();
                    String text = nativeText(document, i, limits.maxTextBytes(), deadline).strip();
                    if (text.isBlank()) {
                        checkRasterDimensions(document.getPage(i));
                        BufferedImage image = renderer.renderImageWithDPI(i, DPI, ImageType.GRAY);
                        try {
                            deadline.check();
                            if ((long) image.getWidth() * image.getHeight() > MAX_PIXELS)
                                throw new PolicyExceeded("OCR raster pixel limit exceeded");
                            text = recognizer.recognize(image, limits.maxTextBytes(), deadline).strip();
                        } finally { image.flush(); }
                    }
                    if (!text.isBlank()) {
                        if (result.size() != 0) result.write('\n');
                        result.write(text.getBytes(StandardCharsets.UTF_8));
                    }
                }
                deadline.check();
                String text = result.text();
                return text.isBlank() ? new Result(Outcome.OCR_REQUIRED, "")
                        : new Result(Outcome.EXTRACTED, text);
            }
        } catch (org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException failure) {
            throw new InvalidPdf("Encrypted PDF", failure);
        }
    }

    private static String nativeText(PDDocument document, int page, int maxBytes, Deadline deadline)
            throws IOException {
        var output = new BoundedBytes(maxBytes, deadline);
        var stripper = new PDFTextStripper();
        stripper.setStartPage(page + 1);
        stripper.setEndPage(page + 1);
        try (var writer = new OutputStreamWriter(output, StandardCharsets.UTF_8)) {
            stripper.writeText(document, writer);
        }
        return output.text();
    }

    private static void checkRasterDimensions(PDPage page) throws PolicyExceeded {
        var box = page.getCropBox();
        double width = Math.ceil(box.getWidth() * (DPI / 72.0f));
        double height = Math.ceil(box.getHeight() * (DPI / 72.0f));
        if (!Double.isFinite(width) || !Double.isFinite(height) || width < 1 || height < 1
                || width > MAX_PIXELS || height > MAX_PIXELS || width * height > MAX_PIXELS)
            throw new PolicyExceeded("OCR raster pixel limit exceeded");
    }

    record Deadline(long started, long budgetNanos) {
        long remaining() throws PolicyExceeded {
            long remaining = budgetNanos - (System.nanoTime() - started);
            if (remaining <= 0) throw new PolicyExceeded("OCR processing deadline exceeded");
            return remaining;
        }
        void check() throws PolicyExceeded { remaining(); }
    }

    private static final class BoundedBytes extends OutputStream {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final int limit;
        private final Deadline deadline;

        BoundedBytes(int limit, Deadline deadline) {
            this.limit = limit;
            this.deadline = deadline;
        }

        private void reserve(int length) throws IOException {
            deadline.check();
            if (length > limit - bytes.size()) throw new PolicyExceeded("OCR text byte limit exceeded");
        }

        @Override public void write(int value) throws IOException {
            reserve(1);
            bytes.write(value);
        }
        @Override public void write(byte[] buffer, int offset, int length) throws IOException {
            java.util.Objects.checkFromIndexSize(offset, length, buffer.length);
            reserve(length);
            bytes.write(buffer, offset, length);
        }
        int size() { return bytes.size(); }
        String text() { return bytes.toString(StandardCharsets.UTF_8); }
    }

    private static final class TesseractRecognizer implements PageRecognizer {
        private final Path executable;
        private final Path scratch;

        TesseractRecognizer(Path executable, Path scratch) {
            this.executable = executable.toAbsolutePath().normalize();
            this.scratch = scratch.toAbsolutePath().normalize();
        }

        @Override
        public String recognize(BufferedImage image, int maxBytes, Deadline deadline) throws IOException {
            deadline.check();
            Path png = Files.createTempFile(scratch, "ocr-page-", ".png");
            Process process = null;
            FutureTask<byte[]> read = null;
            try {
                if (!ImageIO.write(image, "png", png.toFile())) throw new IOException("PNG encoder unavailable");
                deadline.check();
                var builder = new ProcessBuilder(executable.toString(), png.toString(), "stdout",
                        "--tessdata-dir", executable.getParent().resolve("tessdata").toString(),
                        "-l", "eng", "--dpi", Integer.toString(DPI));
                builder.directory(scratch.toFile());
                builder.redirectError(ProcessBuilder.Redirect.DISCARD);
                var environment = builder.environment();
                environment.clear();
                for (String name : java.util.List.of("SystemRoot", "WINDIR")) {
                    String value = System.getenv(name);
                    if (value != null) environment.put(name, value);
                }
                environment.put("TEMP", scratch.toString());
                environment.put("TMP", scratch.toString());
                environment.put("TMPDIR", scratch.toString());
                environment.put("OMP_THREAD_LIMIT", "1");
                process = builder.start();
                process.getOutputStream().close();
                var output = process.getInputStream();
                read = new FutureTask<>(() -> {
                    try (output) { return output.readNBytes(maxBytes + 1); }
                });
                Thread.startVirtualThread(read);

                byte[] bytes = read.get(deadline.remaining(), TimeUnit.NANOSECONDS);
                if (bytes.length > maxBytes) throw new PolicyExceeded("OCR output byte limit exceeded");
                if (!process.waitFor(deadline.remaining(), TimeUnit.NANOSECONDS))
                    throw new PolicyExceeded("OCR subprocess deadline exceeded");
                if (process.exitValue() != 0) throw new IOException("OCR executable failed");
                deadline.check();
                return StandardCharsets.UTF_8.newDecoder()
                        .decode(java.nio.ByteBuffer.wrap(bytes)).toString();
            } catch (TimeoutException failure) {
                throw new PolicyExceeded("OCR subprocess deadline exceeded");
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IOException("OCR interrupted", failure);
            } catch (ExecutionException failure) {
                throw new IOException("OCR output unavailable", failure);
            } finally {
                if (process != null && process.isAlive()) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                    try { process.waitFor(2, TimeUnit.SECONDS); }
                    catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
                }
                if (read != null) read.cancel(true);
                try { Files.deleteIfExists(png); }
                catch (IOException ignored) { /* parent removes the attempt directory */ }
            }
        }
    }
}
