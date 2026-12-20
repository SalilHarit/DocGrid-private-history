package com.codeforgelabs.docgrid.processing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PdfTextProcessorLimitsTests {

    @TempDir
    Path temp;

    @Test
    void rejectsExpiredBudgetBeforeOpeningFile() {

        var clock = new AtomicLong();

        var processor = new PdfTextProcessor(
                clock::getAndIncrement);

        assertThatThrownBy(() -> processor.process(
                temp.resolve("nonexistent.pdf"),
                new DocumentProcessor.Limits(
                        100, 1024, Duration.ofNanos(1))))
                .isInstanceOf(DocumentProcessor.PolicyExceeded.class)
                .hasMessageContaining("time limit");
    }

    @Test
    void rejectsBudgetExhaustedDuringParsing() throws IOException {

        Path file = pdf("Native text");

        var clock = new AtomicLong();

        var processor = new PdfTextProcessor(
                clock::getAndIncrement);

        assertThatThrownBy(() -> processor.process(
                file,
                new DocumentProcessor.Limits(
                        100, 1024, Duration.ofNanos(2))))
                .isInstanceOf(DocumentProcessor.PolicyExceeded.class)
                .hasMessageContaining("time limit");
    }

    @Test
    void enforcesExactUtf8ByteBoundary() throws IOException {

        Path file = pdf("Caf\u00e9");

        var processor = new PdfTextProcessor();

        var reference = processor.process(
                file,
                new DocumentProcessor.Limits(
                        100, 1024, Duration.ofSeconds(30)));

        String text = reference.text();

        assertThat(text.strip()).isEqualTo("Caf\u00e9");

        int bytes = text.getBytes(StandardCharsets.UTF_8).length;

        assertThat(bytes).isGreaterThan(text.length());

        var exact = processor.process(
                file,
                new DocumentProcessor.Limits(
                        100, bytes, Duration.ofSeconds(30)));

        assertThat(exact.text()).isEqualTo(text);

        assertThatThrownBy(() -> processor.process(
                file,
                new DocumentProcessor.Limits(
                        100, bytes - 1, Duration.ofSeconds(30))))
                .isInstanceOf(DocumentProcessor.PolicyExceeded.class)
                .hasMessageContaining("byte limit");
    }

    @Test
    void rejectsMalformedPdfThroughProcessor() throws IOException {

        Path file = temp.resolve("malformed.pdf");

        java.nio.file.Files.writeString(
                file, "%PDF-1.7\ninvalid content");

        assertThatThrownBy(() ->
                new PdfTextProcessor().process(
                        file,
                        new DocumentProcessor.Limits(
                                100, 1024, Duration.ofSeconds(30))))
                .isInstanceOf(IOException.class)
                .isNotInstanceOf(DocumentProcessor.PolicyExceeded.class);
    }

    private Path pdf(String text) throws IOException {

        Path file = temp.resolve("fixture.pdf");

        try (var document = new PDDocument()) {

            var page = new PDPage();

            document.addPage(page);

            try (var content = new PDPageContentStream(document, page)) {

                content.beginText();

                content.setFont(
                        new PDType1Font(
                                Standard14Fonts.FontName.HELVETICA),
                        12);

                content.newLineAtOffset(50, 700);
                content.showText(text);
                content.endText();
            }

            document.save(file.toFile());
        }

        return file;
    }
}