package com.codeforgelabs.docgrid.processing;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.function.LongSupplier;

import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.io.RandomAccessReadBufferedFile;
import org.apache.pdfbox.pdfparser.PDFParser;
import org.apache.pdfbox.text.PDFTextStripper;

public final class PdfTextProcessor implements DocumentProcessor {

    private final LongSupplier nanoTime;

    public PdfTextProcessor() {
        this(System::nanoTime);
    }

    PdfTextProcessor(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
    }

    @Override
    public Result process(Path file, Limits limits)
            throws IOException {

        long started = nanoTime.getAsLong();

        Deadline deadline = new Deadline(
                started,
                limits.timeout().toNanos(),
                nanoTime);

        deadline.check();

        try (var source = new RandomAccessReadBufferedFile(file)) {

            var parser = new PDFParser(
                    source,
                    "",
                    null,
                    null,
                    IOUtils.createTempFileOnlyStreamCache());

            try (var document = parser.parse(false)) {

                deadline.check();

                if (document.isEncrypted()) {
                    throw new InvalidPdf(
                            "Encrypted PDFs are not supported");
                }

                int pages = document.getNumberOfPages();

                if (pages < 1) {
                    throw new InvalidPdf("PDF contains no pages");
                }

                if (pages > limits.maxPages()) {
                    throw new PolicyExceeded("PDF page limit exceeded");
                }

                var output = new BoundedOutput(
                        limits.maxTextBytes(), deadline);

                try (var writer = new OutputStreamWriter(
                        output, StandardCharsets.UTF_8)) {

                    var stripper = new PDFTextStripper() {

                        @Override
                        protected void startPage(
                                org.apache.pdfbox.pdmodel.PDPage page)
                                throws IOException {

                            deadline.check();
                            super.startPage(page);
                        }

                        @Override
                        protected void endPage(
                                org.apache.pdfbox.pdmodel.PDPage page)
                                throws IOException {

                            deadline.check();
                            super.endPage(page);
                        }
                    };

                    stripper.writeText(document, writer);
                }

                deadline.check();

                String text = output.text();

                return text.isBlank()
                        ? new Result(Outcome.OCR_REQUIRED, "")
                        : new Result(Outcome.EXTRACTED, text);
            }
        } catch (org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException failure) {
            throw new InvalidPdf(
                    "Encrypted PDFs are not supported", failure);
        }
    }

    private record Deadline(
            long started,
            long budgetNanos,
            LongSupplier clock) {

        private void check() throws PolicyExceeded {

            if (clock.getAsLong() - started >= budgetNanos) {
                throw new PolicyExceeded(
                        "PDF extraction time limit exceeded");
            }
        }
    }

    private static final class BoundedOutput extends OutputStream {

        private final ByteArrayOutputStream bytes;
        private final int limit;
        private final Deadline deadline;

        private BoundedOutput(int limit, Deadline deadline) {

            this.limit = limit;
            this.deadline = deadline;
            this.bytes = new ByteArrayOutputStream(
                    Math.min(limit, 8192));
        }

        private void requireCapacity(int additional)
                throws PolicyExceeded {

            deadline.check();

            if (additional > limit - bytes.size()) {
                throw new PolicyExceeded(
                        "Extracted text byte limit exceeded");
            }
        }

        @Override
        public void write(int value) throws IOException {

            requireCapacity(1);
            bytes.write(value);
        }

        @Override
        public void write(
                byte[] buffer, int offset, int length)
                throws IOException {

            requireCapacity(length);
            bytes.write(buffer, offset, length);
        }

        private String text() {
            return bytes.toString(StandardCharsets.UTF_8);
        }
    }
}
