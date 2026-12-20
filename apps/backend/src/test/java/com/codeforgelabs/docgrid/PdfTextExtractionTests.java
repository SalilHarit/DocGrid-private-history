package com.codeforgelabs.docgrid;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.codeforgelabs.docgrid.processing.DocumentProcessor;
import com.codeforgelabs.docgrid.processing.PdfTextProcessor;
import java.time.Duration;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.io.RandomAccessReadBufferedFile;
import org.apache.pdfbox.pdfparser.PDFParser;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.text.PDFTextStripper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PdfTextExtractionTests {

    @TempDir
    Path temp;

    @Test
    void extractsNativePdfText() throws IOException {

        Path file = temp.resolve("native.pdf");

        try (var document = new PDDocument()) {

            var page = new PDPage();
            document.addPage(page);

            try (var content = new PDPageContentStream(document, page)) {

                content.beginText();
                content.setFont(
                        new PDType1Font(Standard14Fonts.FontName.HELVETICA),
                        12);

                content.newLineAtOffset(50, 700);
                content.showText("DocGrid native text extraction");
                content.endText();
            }

            document.save(file.toFile());
        }

        var result = new PdfTextProcessor()
                .process(file, new DocumentProcessor.Limits(100, 1024, Duration.ofSeconds(30)));

        assertThat(result.outcome())
                .isEqualTo(DocumentProcessor.Outcome.EXTRACTED);

        assertThat(result.text().strip())
                .isEqualTo("DocGrid native text extraction");
    }

    @Test
    void imageOnlyPdfContainsNoNativeText() throws IOException {

        Path file = temp.resolve("image-only.pdf");

        var image = new BufferedImage(
                400, 100, BufferedImage.TYPE_INT_RGB);

        var graphics = image.createGraphics();

        try {
            graphics.setColor(Color.WHITE);
            graphics.fillRect(0, 0, 400, 100);

            graphics.setColor(Color.BLACK);
            graphics.drawString("Synthetic scanned document", 20, 50);
        } finally {
            graphics.dispose();
        }

        try (var document = new PDDocument()) {

            var page = new PDPage();
            document.addPage(page);

            var embedded = LosslessFactory.createFromImage(
                    document, image);

            try (var content = new PDPageContentStream(document, page)) {
                content.drawImage(embedded, 50, 600, 400, 100);
            }

            document.save(file.toFile());
        }

        var result = new PdfTextProcessor()
                .process(file, new DocumentProcessor.Limits(100, 1024, Duration.ofSeconds(30)));

        assertThat(result.outcome())
                .isEqualTo(DocumentProcessor.Outcome.OCR_REQUIRED);

        assertThat(result.text()).isEmpty();
    }

    @Test
    void rejectsMalformedPdf() throws IOException {

        Path file = temp.resolve("malformed.pdf");

        Files.writeString(file, "%PDF-1.7\ninvalid content");

        assertThatThrownBy(() -> extract(file))
                .isInstanceOf(IOException.class);
    }

    @Test
    void rejectsDocumentsExceedingPageLimit() throws IOException {

        Path file = temp.resolve("multiple-pages.pdf");

        try (var document = new PDDocument()) {
            document.addPage(new PDPage());
            document.addPage(new PDPage());
            document.save(file.toFile());
        }

        assertThatThrownBy(() ->
                new PdfTextProcessor().process(file, new DocumentProcessor.Limits(1, 1024, Duration.ofSeconds(30))))
                .isInstanceOf(DocumentProcessor.PolicyExceeded.class)
                .hasMessageContaining("page");
    }

    @Test
    void rejectsTextExceedingByteLimit() throws IOException {

        Path file = temp.resolve("output-limit.pdf");

        try (var document = new PDDocument()) {

            var page = new PDPage();
            document.addPage(page);

            try (var content = new PDPageContentStream(document, page)) {

                content.beginText();
                content.setFont(
                        new PDType1Font(Standard14Fonts.FontName.HELVETICA),
                        12);
                content.newLineAtOffset(50, 700);
                content.showText("Text exceeding the configured limit");
                content.endText();
            }

            document.save(file.toFile());
        }

        assertThatThrownBy(() ->
                new PdfTextProcessor().process(file, new DocumentProcessor.Limits(100, 8, Duration.ofSeconds(30))))
                .isInstanceOf(DocumentProcessor.PolicyExceeded.class)
                .hasMessageContaining("byte limit");
    }

    private String extract(Path file) throws IOException {

        try (var source = new RandomAccessReadBufferedFile(file)) {

            var parser = new PDFParser(
                    source,
                    "",
                    null,
                    null,
                    IOUtils.createTempFileOnlyStreamCache());

            try (var document = parser.parse(false)) {

                var stripper = new PDFTextStripper();

                return stripper.getText(document);
            }
        }
    }
}