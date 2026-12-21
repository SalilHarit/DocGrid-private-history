package com.codeforgelabs.docgrid;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import com.codeforgelabs.docgrid.document.application.DocumentExtractionService;
import com.codeforgelabs.docgrid.document.application.DocumentReadService;
import com.codeforgelabs.docgrid.processing.DocumentProcessor;
import com.codeforgelabs.docgrid.processing.ExtractionCapacity;
import com.codeforgelabs.docgrid.document.api.ProcessingFailureHttpAdapter;
import com.codeforgelabs.docgrid.processing.ProcessingFailure;
import com.codeforgelabs.docgrid.processing.ProcessingFailure.Code;
import com.codeforgelabs.docgrid.processing.ProcessingFailure.Disposition;
import com.codeforgelabs.docgrid.processing.PdfTextProcessor;
import com.codeforgelabs.docgrid.storage.LocalUploadStorage;
import com.codeforgelabs.docgrid.storage.OriginalContent;

import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;

class ProcessingFailureTests {

    private final UUID document = UUID.randomUUID();
    private final UUID version = UUID.randomUUID();
    private final UUID workspace = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();

    private final ExtractionCapacity capacity =
            new ExtractionCapacity(1);

    @TempDir
    Path temp;

    @Test
    void policyFailureIsPermanent() {

        verifyProcessorFailure(
                new DocumentProcessor.PolicyExceeded("Fixture limit"),
                Code.PROCESSING_LIMIT_EXCEEDED,
                Disposition.PERMANENT,
                422);
    }

    @Test
    void explicitlyInvalidPdfIsPermanent() {

        verifyProcessorFailure(
                new DocumentProcessor.InvalidPdf("Fixture invalid PDF"),
                Code.INVALID_PDF,
                Disposition.PERMANENT,
                422);
    }

    @Test
    void ambiguousIoFailureIsRetryable() {

        verifyProcessorFailure(
                new IOException("Fixture ambiguous IO"),
                Code.PROCESSING_IO_FAILURE,
                Disposition.RETRYABLE,
                422);
    }

    @Test
    void filesystemFailureIsRetryable() {

        verifyProcessorFailure(
                new AccessDeniedException("fixture.pdf"),
                Code.STORAGE_UNAVAILABLE,
                Disposition.RETRYABLE,
                503);
    }

    @Test
    void oversizedInputIsPermanent() {

        var documents = mock(DocumentReadService.class);

        when(documents.downloadVersion(
                document, version, workspace, owner))
                .thenReturn(new DocumentReadService.Download(
                        () -> new ByteArrayInputStream(new byte[0]),
                        50L * 1024 * 1024 + 1, "039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81"));

        var service = service(documents, mustNotProcess());

        expectFailure(
                () -> service.extractVersion(
                        document, version, workspace, owner),
                Code.INPUT_LIMIT_EXCEEDED,
                Disposition.PERMANENT,
                422,
                null);

        assertThat(capacity.availablePermits()).isEqualTo(1);
    }

    @Test
    void capacityRejectionIsNotDocumentFailure() {

        var documents = mock(DocumentReadService.class);

        when(documents.downloadVersion(
                document, version, workspace, owner))
                .thenReturn(original());

        var service = service(documents, mustNotProcess());

        try (var reservation =
                     capacity.tryReserve().orElseThrow()) {

            expectFailure(
                    () -> service.extractVersion(
                            document, version, workspace, owner),
                    Code.CAPACITY_UNAVAILABLE,
                    Disposition.ADMISSION_REJECTED,
                    503,
                    null);

            assertThat(capacity.availablePermits()).isZero();
        }

        assertThat(capacity.availablePermits()).isEqualTo(1);
    }

    @Test
    void missingVersionIsPermanent() {

        var jdbc = mock(JdbcTemplate.class);

        when(jdbc.query(
                anyString(),
                org.mockito.ArgumentMatchers.<RowMapper<Object>>any(),
                eq(document),
                eq(version),
                eq(workspace),
                eq(owner)))
                .thenReturn(List.of());

        var storage = mock(LocalUploadStorage.class);

        var documents = new DocumentReadService(
                jdbc,
                storage,
                mock(PlatformTransactionManager.class));

        expectFailure(
                () -> documents.downloadVersion(
                        document, version, workspace, owner),
                Code.VERSION_NOT_FOUND,
                Disposition.PERMANENT,
                404,
                null);

        verifyNoInteractions(storage);
    }

    @Test
    void databaseFailureIsRetryable() {

        var jdbc = mock(JdbcTemplate.class);

        var cause = new DataAccessResourceFailureException(
                "Injected database failure");

        when(jdbc.query(
                anyString(),
                org.mockito.ArgumentMatchers.<RowMapper<Object>>any(),
                eq(document),
                eq(version),
                eq(workspace),
                eq(owner)))
                .thenThrow(cause);

        var storage = mock(LocalUploadStorage.class);

        var documents = new DocumentReadService(
                jdbc,
                storage,
                mock(PlatformTransactionManager.class));

        expectFailure(
                () -> documents.downloadVersion(
                        document, version, workspace, owner),
                Code.DATABASE_UNAVAILABLE,
                Disposition.RETRYABLE,
                503,
                cause);

        verifyNoInteractions(storage);
    }

    @Test
    void originalReadFailureIsRetryable() {

        var documents = mock(DocumentReadService.class);

        var cause = new IOException("Injected original read failure");

        var resource = mock(OriginalContent.class);

        try {
            when(resource.openStream()).thenThrow(cause);
        } catch (IOException failure) {
            throw new AssertionError(failure);
        }

        when(documents.downloadVersion(
                document, version, workspace, owner))
                .thenReturn(new DocumentReadService.Download(
                        resource, 3, "039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81"));

        var service = service(documents, mustNotProcess());

        expectFailure(
                () -> service.extractVersion(
                        document, version, workspace, owner),
                Code.STORAGE_UNAVAILABLE,
                Disposition.RETRYABLE,
                503,
                cause);

        assertThat(capacity.availablePermits()).isEqualTo(1);
    }

    @Test
    void passwordProtectedPdfIsExplicitlyInvalid()
            throws IOException {

        Path file = temp.resolve("encrypted.pdf");

        try (var pdf =
                     new org.apache.pdfbox.pdmodel.PDDocument()) {

            pdf.addPage(
                    new org.apache.pdfbox.pdmodel.PDPage());

            var policy =
                    new org.apache.pdfbox.pdmodel.encryption
                            .StandardProtectionPolicy(
                                    "owner-secret",
                                    "user-secret",
                                    new org.apache.pdfbox.pdmodel
                                            .encryption.AccessPermission());

            policy.setEncryptionKeyLength(128);

            pdf.protect(policy);
            pdf.save(file.toFile());
        }

        assertThatThrownBy(() ->
                new PdfTextProcessor().process(
                        file,
                        new DocumentProcessor.Limits(
                                100, 1024, Duration.ofSeconds(30))))
                .isInstanceOf(DocumentProcessor.InvalidPdf.class)
                .hasMessageContaining("Encrypted PDFs");
    }

    @Test
    void malformedPdfIsNotAutomaticallyPermanent()
            throws IOException {

        Path file = temp.resolve("malformed.pdf");

        Files.writeString(file, "%PDF-1.7\ninvalid content");

        assertThatThrownBy(() ->
                new PdfTextProcessor().process(
                        file,
                        new DocumentProcessor.Limits(
                                100, 1024, Duration.ofSeconds(30))))
                .isInstanceOf(IOException.class)
                .isNotInstanceOf(DocumentProcessor.InvalidPdf.class)
                .isNotInstanceOf(DocumentProcessor.PolicyExceeded.class);
    }

    @Test
    void ocrRequiredIsSuccessfulProcessing() {

        var documents = mock(DocumentReadService.class);

        when(documents.downloadVersion(
                document, version, workspace, owner))
                .thenReturn(original());

        var service = service(
                documents,
                (file, limits) -> new DocumentProcessor.Result(
                        DocumentProcessor.Outcome.OCR_REQUIRED, ""));

        try (var reservation =
                     capacity.tryReserve().orElseThrow()) {

            var extraction = service.extractReservedVersion(
                    document, version, workspace, owner, reservation);

            assertThat(extraction.outcome())
                    .isEqualTo(DocumentProcessor.Outcome.OCR_REQUIRED);

            assertThat(extraction.text()).isEmpty();

            assertThat(capacity.availablePermits()).isEqualTo(1);
        }
    }

    private void verifyProcessorFailure(
            IOException cause,
            Code code,
            Disposition disposition,
            int status) {

        var documents = mock(DocumentReadService.class);

        when(documents.downloadVersion(
                document, version, workspace, owner))
                .thenReturn(original());

        var temporary = new AtomicReference<Path>();

        var service = service(documents, (file, limits) -> {

            temporary.set(file);

            throw cause;
        });

        try (var reservation =
                     capacity.tryReserve().orElseThrow()) {

            expectFailure(
                    () -> service.extractReservedVersion(
                            document, version, workspace,
                            owner, reservation),
                    code,
                    disposition,
                    status,
                    cause);

            assertThat(capacity.availablePermits()).isEqualTo(1);

            assertThat(temporary.get()).isNotNull();
            assertThat(temporary.get()).doesNotExist();
        }

        assertThat(capacity.availablePermits()).isEqualTo(1);
    }

    private DocumentExtractionService service(
            DocumentReadService documents,
            DocumentProcessor processor) {

        return new DocumentExtractionService(
                documents, processor, 100, 1024, 30, capacity);
    }

    private static DocumentProcessor mustNotProcess() {

        return (file, limits) -> {
            throw new AssertionError("Processor must not execute");
        };
    }

    private static DocumentReadService.Download original() {

        byte[] bytes = {1, 2, 3};

        return new DocumentReadService.Download(
                () -> new ByteArrayInputStream(bytes), bytes.length, "039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81");
    }

    private static void expectFailure(
            Runnable action,
            Code code,
            Disposition disposition,
            int status,
            Throwable cause) {

        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(
                        ProcessingFailure.class,
                        failure -> {

                            assertThat(failure.code())
                                    .isEqualTo(code);

                            assertThat(failure.disposition())
                                    .isEqualTo(disposition);

                            assertThat(failure.retryable())
                                    .isEqualTo(
                                            disposition ==
                                            Disposition.RETRYABLE);

                            assertThat(ProcessingFailureHttpAdapter.statusFor(failure.code()).value())
                                    .isEqualTo(status);

                            if (cause != null) {
                                assertThat(failure.getCause())
                                        .isSameAs(cause);
                            }
                        });
    }
}
