package com.codeforgelabs.docgrid.processing;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OcrPdfProcessorTests {
    @TempDir Path root;

    private static DocumentProcessor.Limits limits(int pages, int bytes) {
        return new DocumentProcessor.Limits(pages, bytes, Duration.ofSeconds(30));
    }

    private Path pdf(boolean nativePage, PDRectangle blankPage) throws Exception {
        Path target = root.resolve("input.pdf");
        try (var document = new PDDocument()) {
            if (nativePage) {
                var page = new PDPage(PDRectangle.LETTER);
                document.addPage(page);
                try (var content = new PDPageContentStream(document, page)) {
                    content.beginText();
                    content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 16);
                    content.newLineAtOffset(40, 700);
                    content.showText("Native page");
                    content.endText();
                }
            }
            if (blankPage != null) document.addPage(new PDPage(blankPage));
            document.save(target.toFile());
        }
        return target;
    }

    @Test void preservesNativeTextWithoutInvokingOcr() throws Exception {
        var processor = new OcrPdfProcessor((image, max, deadline) -> {
            throw new AssertionError("Native text must bypass OCR");
        });
        assertThat(processor.process(pdf(true, null), limits(20, 1024)).text()).isEqualTo("Native page");
    }

    @Test void mixedPagesPreserveOrderAndRenderOnlyBlankNativePage() throws Exception {
        AtomicInteger invoked = new AtomicInteger();
        var processor = new OcrPdfProcessor((image, max, deadline) -> {
            invoked.incrementAndGet();
            assertThat(image.getWidth()).isPositive();
            assertThat((long) image.getWidth() * image.getHeight()).isLessThanOrEqualTo(OcrPdfProcessor.MAX_PIXELS);
            return "Recognized scan";
        });
        var result = processor.process(pdf(true, PDRectangle.LETTER), limits(20, 1024));
        assertThat(result.outcome()).isEqualTo(DocumentProcessor.Outcome.EXTRACTED);
        assertThat(result.text()).isEqualTo("Native page\nRecognized scan");
        assertThat(invoked.get()).isEqualTo(1);
    }

    @Test void rejectsOversizedRasterBeforeRecognizer() throws Exception {
        var processor = new OcrPdfProcessor((image, max, deadline) -> {
            throw new AssertionError("Oversized page must never reach recognizer");
        });
        Path input = pdf(false, new PDRectangle(10000, 10000));
        assertThatThrownBy(() -> processor.process(input, limits(20, 1024)))
                .isInstanceOf(DocumentProcessor.PolicyExceeded.class)
                .hasMessageContaining("raster pixel limit");
    }

    @Test void rejectsCombinedUtf8OutputOverLimit() throws Exception {
        var processor = new OcrPdfProcessor((image, max, deadline) -> "x".repeat(100));
        Path input = pdf(true, PDRectangle.LETTER);
        assertThatThrownBy(() -> processor.process(input, limits(20, 100)))
                .isInstanceOf(DocumentProcessor.PolicyExceeded.class);
    }

    @Test void blankOcrResultUsesExistingOutcome() throws Exception {
        var processor = new OcrPdfProcessor((image, max, deadline) -> " \n ");
        var result = processor.process(pdf(false, PDRectangle.LETTER), limits(20, 1024));
        assertThat(result.outcome()).isEqualTo(DocumentProcessor.Outcome.OCR_REQUIRED);
        assertThat(result.text()).isEmpty();
    }

    @Test void rejectsTooManyPagesBeforeProcessing() throws Exception {
        var processor = new OcrPdfProcessor((image, max, deadline) -> {
            throw new AssertionError("Page cap must be enforced first");
        });
        Path input = pdf(true, PDRectangle.LETTER);
        assertThatThrownBy(() -> processor.process(input, limits(1, 1024)))
                .isInstanceOf(DocumentProcessor.PolicyExceeded.class)
                .hasMessageContaining("page limit");
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(
            named = "DOCGRID_OCR_TESSERACT", matches = ".+")
    void realTesseractRecognizesImageOnlyPdfThroughChildProtocol() throws Exception {
        Path input = root.resolve("scan.pdf");
        var raster = new java.awt.image.BufferedImage(1200, 300, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var graphics = raster.createGraphics();
        try {
            graphics.setColor(java.awt.Color.WHITE);
            graphics.fillRect(0, 0, 1200, 300);
            graphics.setColor(java.awt.Color.BLACK);
            graphics.setFont(new java.awt.Font(java.awt.Font.SANS_SERIF, java.awt.Font.BOLD, 74));
            graphics.drawString("DOCGRID SAMPLE 12345", 35, 165);
        } finally { graphics.dispose(); }
        try (var document = new PDDocument()) {
            var page = new PDPage(new PDRectangle(600, 150));
            document.addPage(page);
            try (var content = new PDPageContentStream(document, page)) {
                content.drawImage(org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory
                        .createFromImage(document, raster), 0, 0, 600, 150);
            }
            document.save(input.toFile());
        } finally { raster.flush(); }
        int exit = OcrChildMain.run(new String[] {
                input.toString(), root.toString(), System.getenv("DOCGRID_OCR_TESSERACT"),
                "20", "1048576", "60000"
        });
        assertThat(exit).isZero();
        assertThat(java.nio.file.Files.readString(root.resolve(OcrChildMain.RESULT_FILE)))
                .contains("DOCGRID", "12345");
        try (var paths = java.nio.file.Files.list(root)) {
            assertThat(paths.noneMatch(p -> p.getFileName().toString().endsWith(".png"))).isTrue();
        }
    }
}
