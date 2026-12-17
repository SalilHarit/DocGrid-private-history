package com.codeforgelabs.docgrid.processing;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.io.RandomAccessReadBufferedFile;
import org.apache.pdfbox.pdfparser.PDFParser;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("dev")
public class PdfBoxTextProcessor implements DocumentTextProcessor {
    private final int maxPages;
    private final int maxTextBytes;

    public PdfBoxTextProcessor(@Value("${docgrid.extraction.max-pages}") int maxPages,
            @Value("${docgrid.extraction.max-text-bytes}") int maxTextBytes) {
        if (maxPages < 1 || maxPages > 100 || maxTextBytes < 1 || maxTextBytes > 1024 * 1024) {
            throw new IllegalArgumentException("Extraction requires limits within 100 pages and 1 MiB of text");
        }
        this.maxPages = maxPages;
        this.maxTextBytes = maxTextBytes;
    }

    @Override
    public String extract(Path original) throws IOException {
        checkInterrupted();
        try (var source = new RandomAccessReadBufferedFile(original)) {
            var parser = new PDFParser(source, "", null, null, IOUtils.createTempFileOnlyStreamCache());
            try (var document = parser.parse(false)) {
                int pages = document.getNumberOfPages();
                if (pages > maxPages) {
                    throw new LimitExceeded("PDF exceeds the extraction page limit");
                }
                if (document.isEncrypted() || pages < 1) {
                    throw new IOException("PDF must be readable and contain a page");
                }

                var text = new LimitedText(maxTextBytes);
                var stripper = new PDFTextStripper() {
                    @Override
                    protected void startPage(PDPage page) throws IOException {
                        checkInterrupted();
                        super.startPage(page);
                    }
                };
                stripper.setSortByPosition(true);
                try (var writer = new OutputStreamWriter(text, StandardCharsets.UTF_8)) {
                    stripper.writeText(document, writer);
                }
                return text.utf8();
            }
        }
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("PDF extraction cancelled");
        }
    }

    private static final class LimitedText extends OutputStream {
        private final ByteArrayOutputStream bytes;
        private final int limit;

        LimitedText(int limit) {
            this.limit = limit;
            bytes = new ByteArrayOutputStream(Math.min(limit, 8192));
        }

        @Override
        public void write(int value) throws IOException {
            ensureCapacity(1);
            bytes.write(value);
        }

        @Override
        public void write(byte[] source, int offset, int length) throws IOException {
            ensureCapacity(length);
            bytes.write(source, offset, length);
        }

        private void ensureCapacity(int length) throws IOException {
            checkInterrupted();
            if (length > limit - bytes.size()) {
                throw new LimitExceeded("Extracted text exceeds the UTF-8 byte limit");
            }
        }

        String utf8() {
            return bytes.toString(StandardCharsets.UTF_8);
        }
    }
}
