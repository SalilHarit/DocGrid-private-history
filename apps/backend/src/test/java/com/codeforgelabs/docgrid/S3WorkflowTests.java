package com.codeforgelabs.docgrid;

import com.codeforgelabs.docgrid.document.application.DocumentReadService;
import com.codeforgelabs.docgrid.document.application.DocumentUploadService;
import com.codeforgelabs.docgrid.document.application.UploadRecoveryCoordinator;
import com.codeforgelabs.docgrid.document.persistence.UploadAttemptRepository;
import com.codeforgelabs.docgrid.job.application.JobSubmissionService;
import com.codeforgelabs.docgrid.storage.JobResultStorage;
import com.codeforgelabs.docgrid.storage.OriginalDocumentReader;
import com.codeforgelabs.docgrid.storage.UploadStagingStorage;
import com.codeforgelabs.docgrid.storage.UploadRecoveryStorage;
import com.codeforgelabs.docgrid.storage.s3.S3JobResultStorage;
import com.codeforgelabs.docgrid.storage.s3.S3OriginalDocumentReader;
import com.codeforgelabs.docgrid.storage.s3.S3UploadStorage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.UUID;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "DOCGRID_S3_TEST", matches = "true")
@ActiveProfiles("dev")
@Import(PostgreSqlMigrationTests.ContainerConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    useMainMethod = SpringBootTest.UseMainMethod.ALWAYS, properties = {
        "docgrid.test.suite=s3-workflow",
        "DOCGRID_DB_RUNTIME_PASSWORD=test",
        "DOCGRID_DB_MIGRATION_PASSWORD=test",
        "DOCGRID_DEV_PASSWORD=s3-workflow-test",
        "spring.security.user.name=s3-workflow",
        "spring.security.user.password=s3-workflow-test",
        "docgrid.storage.provider=s3",
        "docgrid.jobs.enabled=true",
        "docgrid.jobs.workers=2",
        "docgrid.jobs.heartbeat-interval=100ms",
        "docgrid.extraction.slots=2",
        "docgrid.jobs.dispatch-interval=50ms",
        "docgrid.jobs.recovery-interval=100ms"
})
@Timeout(120)
class S3WorkflowTests {
    @TempDir static Path temporary;
    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        registry.add("docgrid.storage.root", () -> temporary.resolve("staging").toString());
        registry.add("docgrid.storage.s3.credentials-directory",
                () -> System.getenv("DOCGRID_S3_SECRETS"));
    }

    @Autowired DocumentUploadService uploads;
    @Autowired DocumentReadService reads;
    @Autowired JobSubmissionService jobs;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;
    @Autowired UploadStagingStorage staging;
    @Autowired UploadRecoveryStorage recoveryStorage;
    @Autowired UploadRecoveryCoordinator coordinator;
    @Autowired UploadAttemptRepository attempts;
    @Autowired OriginalDocumentReader originals;
    @Autowired JobResultStorage results;
    @Autowired @Qualifier("docgridS3Api") S3Client api;
    @Autowired @Qualifier("docgridS3Recovery") S3Client recovery;

    @Test void uploadedPdfIsProcessedFromObjectStoreAndResultMatchesDurableDescriptor() throws Exception {
        assertEquals("docgrid_test", jdbc.queryForObject("SELECT current_database()", String.class));
        assertInstanceOf(S3UploadStorage.class, staging);
        assertSame(staging, recoveryStorage);
        assertInstanceOf(S3OriginalDocumentReader.class, originals);
        assertInstanceOf(S3JobResultStorage.class, results);

        byte[] pdf = pdf();
        var document = uploads.upload(new ByteArrayInputStream(pdf), 1024 * 1024,
                "s3-workflow-" + UUID.randomUUID() + ".pdf", "s3-workflow");
        String originalKey = jdbc.queryForObject("""
                SELECT o.storage_key FROM docgrid.document_version v
                JOIN docgrid.stored_object o ON o.id = v.object_id
                WHERE v.id = ?
                """, String.class, document.versionId());
        UUID job = null;
        String resultKey = null;
        try {
            try (var stream = reads.download("s3-workflow", document.id()).content().openStream()) {
                assertArrayEquals(pdf, stream.readAllBytes());
            }
            assertArrayEquals(pdf, api.getObjectAsBytes(
                    r -> r.bucket("docgrid-originals").key(originalKey)).asByteArray());
            assertEquals("PUBLISHED", jdbc.queryForObject(
                    "SELECT state FROM docgrid.upload_attempt WHERE storage_key = ?",
                    String.class, originalKey));

            job = jobs.submit("s3-workflow", UUID.randomUUID().toString(),
                    document.versionId(), "EXTRACT_TEXT").id();
            long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
            String state;
            do {
                state = jdbc.queryForObject("SELECT state FROM docgrid.processing_job WHERE id = ?",
                        String.class, job);
                if ("SUCCEEDED".equals(state) || "FAILED".equals(state) || "CANCELLED".equals(state)) break;
                Thread.sleep(100);
            } while (System.nanoTime() < deadline);
            assertEquals("SUCCEEDED", state);
            resultKey = jdbc.queryForObject("SELECT result_key FROM docgrid.processing_job WHERE id = ?",
                    String.class, job);
            String key = resultKey;
            byte[] payload = api.getObjectAsBytes(
                    r -> r.bucket("docgrid-results").key(key)).asByteArray();
            assertEquals(payload.length, jdbc.queryForObject(
                    "SELECT result_size_bytes FROM docgrid.processing_job WHERE id = ?", Long.class, job).longValue());
            assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(payload),
                    jdbc.queryForObject("SELECT result_sha256 FROM docgrid.processing_job WHERE id = ?", byte[].class, job));
            assertTrue(json.readTree(payload).path("text").asString().contains("DOCGRID OBJECT STORAGE"));
            assertEquals(1, jdbc.queryForObject(
                    "SELECT attempt_count FROM docgrid.processing_job WHERE id = ?", Integer.class, job));
            System.out.println("S3_WORKFLOW_VERIFIED job=" + job + " integrity=matched");
        } finally {
            // Database is disposable; remove only this test's generated object keys.
            if (resultKey != null) {
                String key = resultKey;
                recovery.deleteObject(r -> r.bucket("docgrid-results").key(key));
            }
            recovery.deleteObject(r -> r.bucket("docgrid-originals").key(originalKey));
        }
    }

    @Test void abandonedOwnedOriginalTransitionsToReclaimed() throws Exception {
        UUID object = UUID.randomUUID(), attempt = UUID.randomUUID();
        String key = object + "/original.pdf";
        staging.prepareNewObject(object);
        attempts.create(attempt, object, key, Duration.ofMinutes(5));
        try {
            try (var staged = staging.stage(new ByteArrayInputStream(pdf()), 1024 * 1024, object)) {
                staging.promote(staged, object, attempt);
            }
            assertTrue(attempts.abandon(attempt, 1));
            coordinator.recover(attempt, object, key);
            long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
            String state;
            do {
                state = jdbc.queryForObject("SELECT state FROM docgrid.upload_attempt WHERE id = ?",
                        String.class, attempt);
                if ("RECLAIMED".equals(state) || "RECOVERY_FAILED".equals(state)) break;
                Thread.sleep(100);
            } while (System.nanoTime() < deadline);
            assertEquals("RECLAIMED", state);
            assertEquals(404, assertThrows(S3Exception.class, () -> api.headObject(
                    r -> r.bucket("docgrid-originals").key(key))).statusCode());
        } finally {
            recovery.deleteObject(r -> r.bucket("docgrid-originals").key(key));
        }
    }

    private static byte[] pdf() throws Exception {
        try (var document = new PDDocument(); var bytes = new ByteArrayOutputStream()) {
            var page = new PDPage();
            document.addPage(page);
            try (var content = new PDPageContentStream(document, page)) {
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                content.newLineAtOffset(72, 720);
                content.showText("DOCGRID OBJECT STORAGE");
                content.endText();
            }
            document.save(bytes);
            return bytes.toByteArray();
        }
    }
}
