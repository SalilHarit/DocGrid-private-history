package com.codeforgelabs.docgrid.processing;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

class PdfTextProcessorTimingTests {

    @TempDir
    Path temp;

    @Test
    @Timeout(120)
    void recordsNativeExtractionTiming() throws IOException {

        var processor = new PdfTextProcessor();

        var limits = new DocumentProcessor.Limits(
                100,
                1024 * 1024,
                Duration.ofSeconds(30));

        for (int pages : new int[] {1, 10, 100}) {

            Path file = fixture(pages);

            // Warm up before measured executions.
            processor.process(file, limits);

            for (int repetition = 1; repetition <= 3; repetition++) {

                long started = System.nanoTime();

                var result = processor.process(file, limits);

                double elapsedMs =
                        (System.nanoTime() - started) / 1_000_000.0;

                assertThat(result.outcome())
                        .isEqualTo(DocumentProcessor.Outcome.EXTRACTED);

                assertThat(result.text().lines().count())
                        .isEqualTo(pages);

                assertThat(result.text())
                        .contains("Synthetic document page " + pages);

                int outputBytes = result.text()
                        .getBytes(StandardCharsets.UTF_8).length;

                System.out.printf(
                        Locale.ROOT,
                        "EXTRACTION_TIMING pages=%d repetition=%d "
                                + "inputBytes=%d outputBytes=%d elapsedMs=%.3f%n",
                        pages,
                        repetition,
                        Files.size(file),
                        outputBytes,
                        elapsedMs);
            }
        }

        System.out.println(
                "RESULT=NATIVE_EXTRACTION_TIMING_COMPLETE");
    }

    private Path fixture(int pages) throws IOException {

        Path file = temp.resolve("pages-" + pages + ".pdf");

        try (var document = new PDDocument()) {

            var font = new PDType1Font(
                    Standard14Fonts.FontName.HELVETICA);

            for (int pageNumber = 1;
                 pageNumber <= pages;
                 pageNumber++) {

                var page = new PDPage();

                document.addPage(page);

                try (var content = new PDPageContentStream(
                        document, page)) {

                    content.beginText();
                    content.setFont(font, 12);
                    content.newLineAtOffset(50, 700);

                    content.showText(
                            "Synthetic document page " + pageNumber);

                    content.endText();
                }
            }

            document.save(file.toFile());
        }

        return file;
    }
}