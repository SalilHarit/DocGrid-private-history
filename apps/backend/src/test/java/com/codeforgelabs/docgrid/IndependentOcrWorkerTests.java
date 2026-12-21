package com.codeforgelabs.docgrid;

import com.codeforgelabs.docgrid.document.application.DocumentUploadService;
import com.codeforgelabs.docgrid.job.application.JobSubmissionService;
import com.codeforgelabs.docgrid.job.infrastructure.HttpJobCoordinationClient;
import com.codeforgelabs.docgrid.storage.PublishedResult;
import java.awt.Color;
import java.awt.Font;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "DOCGRID_S3_TEST", matches = "true")
@EnabledIfEnvironmentVariable(named = "DOCGRID_OCR_TESSERACT", matches = ".+")
@ActiveProfiles("dev")
@Import(PostgreSqlMigrationTests.ContainerConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS, properties = {
        "docgrid.test.suite=independent-ocr-worker",
        "DOCGRID_DB_RUNTIME_PASSWORD=test",
        "DOCGRID_DB_MIGRATION_PASSWORD=test",
        "DOCGRID_DEV_PASSWORD=ocr-fixture-owner-password",
        "spring.security.user.name=ocr-fixture-owner",
        "spring.security.user.password=ocr-fixture-owner-password",
        "DOCGRID_WORKER_USER=ocr-worker-a",
        "DOCGRID_WORKER_PASSWORD=synthetic-ocr-worker-a-password-1234567890",
        "DOCGRID_WORKER_SECOND_USER=ocr-worker-b",
        "DOCGRID_WORKER_SECOND_PASSWORD=synthetic-ocr-worker-b-password-1234567890",
        "docgrid.storage.provider=s3",
        "docgrid.jobs.remote.enabled=true",
        "docgrid.jobs.enabled=true",
        "docgrid.jobs.local-dispatch-enabled=false",
        "docgrid.jobs.recovery-interval=250ms"
})
@Timeout(180)
class IndependentOcrWorkerTests {
    private static final String OWNER = "ocr-fixture-owner";
    private static final String OWNER_PASSWORD = "ocr-fixture-owner-password";
    private static final String A = "ocr-worker-a";
    private static final String B = "ocr-worker-b";
    private static final String PA = "synthetic-ocr-worker-a-password-1234567890";
    private static final String PB = "synthetic-ocr-worker-b-password-1234567890";

    @TempDir static Path temporary;
    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        registry.add("docgrid.storage.root", () -> temporary.resolve("staging").toString());
        registry.add("docgrid.storage.s3.credentials-directory", () -> System.getenv("DOCGRID_S3_SECRETS"));
    }

    @LocalServerPort int port;
    @Autowired DocumentUploadService uploads;
    @Autowired JobSubmissionService jobs;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;
    @Autowired @Qualifier("docgridS3Api") S3Client apiStorage;
    @Autowired @Qualifier("docgridS3Recovery") S3Client recovery;

    @Test void packagedWorkerRecognizesScannedPdfAndPublishesVerifiedResult() throws Exception {
        try (var fixture = fixture(1); var legacy = client(A, PA)) {
            assertTrue(legacy.claimRemote().isEmpty(), "Native-only claim must skip OCR");
            assertEquals("QUEUED", state(fixture.job));
            assertEquals(0, attemptCount(fixture.job));

            try (var worker = startWorker(A, PA)) {
                await(() -> completed(fixture.job), Duration.ofSeconds(70),
                        "OCR did not complete; state=" + state(fixture.job));
                assertEquals(1, attemptCount(fixture.job));
                verifyResult(fixture);
                assertTrue(worker.process.isAlive(), "Worker should remain available");
            }
        }
    }

    @Test void forcedWorkerDeathDuringTesseractRecoversWithNewLease() throws Exception {
        try (var fixture = fixture(12)) {
            UUID firstToken;
            ProcessHandle child;
            ProcessHandle nativeProcess;
            try (var first = startWorker(A, PA)) {
                // Observe a real grandchild before killing the worker, not merely a RUNNING row.
                long deadline = System.nanoTime() + Duration.ofSeconds(35).toNanos();
                ProcessHandle[] tree = null;
                while (System.nanoTime() < deadline && tree == null) {
                    tree = first.activeOcrTree();
                    if (tree == null) {
                        assertTrue(first.process.isAlive(), "First worker exited before OCR execution");
                        assertNotEquals("SUCCEEDED", state(fixture.job), "OCR completed before crash barrier");
                        Thread.sleep(20);
                    }
                }
                assertNotNull(tree, "No live child JVM and Tesseract descendant observed");
                child = tree[0];
                nativeProcess = tree[1];
                assertEquals("RUNNING", state(fixture.job));
                firstToken = jdbc.queryForObject("""
                        SELECT lease_token FROM docgrid.processing_job WHERE id=?
                        """, UUID.class, fixture.job);
                assertNotNull(firstToken);
                assertTrue(first.process.destroyForcibly().waitFor(10, TimeUnit.SECONDS));
                assertFalse(first.process.isAlive());
                assertEquals("RUNNING", state(fixture.job), "Crash must leave a durable leased job");
                assertOwnerApiHealthy(fixture.job);

                await(() -> !child.isAlive() && !nativeProcess.isAlive(), Duration.ofSeconds(10),
                        "Child or observed Tesseract process survived forced worker death");
                System.out.println("OCR_CRASH_BARRIER_VERIFIED job=" + fixture.job);
            }

            // Wait for real coordinator recovery; no direct SQL alteration of lease timestamps.
            await(() -> state(fixture.job).equals("RETRY_WAIT"), Duration.ofSeconds(80),
                    "Expired OCR lease was not recovered");
            assertEquals("EXPIRED", jdbc.queryForObject(
                    "SELECT outcome FROM docgrid.job_attempt WHERE id=?", String.class, firstToken));
            assertEquals(1, attemptCount(fixture.job));
            assertOwnerApiHealthy(fixture.job);

            try (var replacement = startWorker(B, PB); var stale = client(A, PA)) {
                await(() -> completed(fixture.job), Duration.ofSeconds(70),
                        "Replacement worker did not complete recovered OCR");
                assertEquals(2, attemptCount(fixture.job));
                UUID secondToken = jdbc.queryForObject("""
                        SELECT id FROM docgrid.job_attempt WHERE job_id=? AND outcome='SUCCEEDED'
                        """, UUID.class, fixture.job);
                assertNotEquals(firstToken, secondToken);
                assertEquals(B, jdbc.queryForObject(
                        "SELECT worker_id FROM docgrid.job_attempt WHERE id=?", String.class, secondToken));
                assertFalse(stale.heartbeat(fixture.job, firstToken));
                assertFalse(stale.complete(fixture.job, firstToken, new PublishedResult(
                        PublishedResult.keyFor(fixture.job, firstToken), 10L, "0".repeat(64))));
                verifyResult(fixture);
                System.out.println("T07_OCR_RECOVERY_VERIFIED job=" + fixture.job);
            }
        }
    }

    private void verifyResult(Fixture fixture) throws Exception {
        UUID token = jdbc.queryForObject("""
                SELECT id FROM docgrid.job_attempt WHERE job_id=? AND outcome='SUCCEEDED'
                """, UUID.class, fixture.job);
        assertNotNull(token);
        String key = jdbc.queryForObject("SELECT result_key FROM docgrid.processing_job WHERE id=?",
                String.class, fixture.job);
        assertEquals(PublishedResult.keyFor(fixture.job, token), key);
        long size = jdbc.queryForObject("SELECT result_size_bytes FROM docgrid.processing_job WHERE id=?",
                Long.class, fixture.job);
        assertTrue(size > 0 && size <= 2 * 1024 * 1024);
        byte[] bytes;
        try (var stream = apiStorage.getObject(r -> r.bucket("docgrid-results").key(key))) {
            bytes = stream.readNBytes(Math.toIntExact(size) + 1);
        }
        assertEquals(size, bytes.length);
        assertEquals(jdbc.queryForObject("""
                SELECT encode(result_sha256,'hex') FROM docgrid.processing_job WHERE id=?
                """, String.class, fixture.job),
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        var envelope = json.readTree(bytes);
        assertEquals(1, envelope.path("schemaVersion").asInt());
        assertEquals(fixture.document.toString(), envelope.path("documentId").asText());
        assertEquals(fixture.job.toString(), envelope.path("jobId").asText());
        assertEquals(token.toString(), envelope.path("leaseToken").asText());
        assertEquals("EXTRACTED", envelope.path("outcome").asText());
        assertTrue(envelope.path("text").asText().contains("DOCGRID"));
        assertTrue(envelope.path("text").asText().contains("12345"));
        assertEquals(1, jdbc.queryForObject("""
                SELECT count(*) FROM docgrid.job_attempt WHERE job_id=? AND outcome='SUCCEEDED'
                """, Integer.class, fixture.job));
        System.out.println("OCR_RESULT_INTEGRITY_VERIFIED job=" + fixture.job);
    }

    private void assertOwnerApiHealthy(UUID job) throws Exception {
        try (var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()) {
            var request = HttpRequest.newBuilder(endpoint().resolve("/api/v1/jobs/" + job))
                    .timeout(Duration.ofSeconds(5))
                    .header("Authorization", "Basic " + Base64.getEncoder().encodeToString(
                            (OWNER + ":" + OWNER_PASSWORD).getBytes(StandardCharsets.UTF_8)))
                    .GET().build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            assertEquals(job.toString(), json.readTree(response.body()).path("id").asText());
        }
    }

    private URI endpoint() { return URI.create("http://127.0.0.1:" + port); }
    private HttpJobCoordinationClient client(String user, String password) {
        return new HttpJobCoordinationClient(endpoint(), user, password, json);
    }
    private String state(UUID job) {
        return jdbc.queryForObject("SELECT state FROM docgrid.processing_job WHERE id=?", String.class, job);
    }
    private boolean completed(UUID job) {
        String current = state(job);
        if ("FAILED".equals(current) || "CANCELLED".equals(current)) {
            fail("OCR terminated in " + current + ", error=" + jdbc.queryForObject(
                    "SELECT error_code FROM docgrid.processing_job WHERE id=?", String.class, job));
        }
        return "SUCCEEDED".equals(current);
    }
    private int attemptCount(UUID job) {
        return jdbc.queryForObject("SELECT attempt_count FROM docgrid.processing_job WHERE id=?", Integer.class, job);
    }

    private Worker startWorker(String name, String password) throws Exception {
        Path dist = Path.of(System.getProperty("docgrid.test.workerDist")).toAbsolutePath();
        Path work = Files.createTempDirectory(temporary, "worker-");
        Path log = work.resolve("worker.log");
        Path javaExe = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win")
                        ? "java.exe" : "java");
        String cp = dist.resolve("classes") + java.io.File.pathSeparator
                + dist.resolve("lib") + java.io.File.separator + "*";
        var builder = new ProcessBuilder(javaExe.toString(), "-Djava.io.tmpdir=" + work,
                "-cp", cp, "com.codeforgelabs.docgrid.worker.WorkerMain");
        builder.directory(work.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
        var env = builder.environment();
        env.clear();
        for (String key : List.of("SystemRoot", "WINDIR")) {
            String value = System.getenv(key);
            if (value != null) env.put(key, value);
        }
        env.put("TEMP", work.toString());
        env.put("TMP", work.toString());
        env.put("TMPDIR", work.toString());
        env.put("DOCGRID_WORKER_USER", name);
        env.put("DOCGRID_WORKER_PASSWORD", password);
        env.put("DOCGRID_WORKER_API", endpoint().toString());
        env.put("DOCGRID_WORKER_SLOTS", "1");
        env.put("DOCGRID_WORKER_S3_FILE", Path.of(System.getenv("DOCGRID_S3_SECRETS"),
                "docgrid-worker.json").toAbsolutePath().toString());
        env.put("DOCGRID_OCR_TESSERACT", Path.of(System.getenv("DOCGRID_OCR_TESSERACT")).toAbsolutePath().toString());
        Worker worker = new Worker(builder.start());
        try {
            await(() -> {
                if (!worker.process.isAlive()) fail("Worker exited during startup: " + worker.process.exitValue());
                try { return Files.exists(log) && Files.readString(log).contains("WORKER_READY"); }
                catch (java.io.IOException unavailable) { return false; }
            }, Duration.ofSeconds(15), "Packaged worker did not become ready");
            return worker;
        } catch (Throwable failure) {
            worker.close();
            throw failure;
        }
    }

    private static final class Worker implements AutoCloseable {
        private final Process process;
        private final Set<ProcessHandle> observed = new HashSet<>();
        Worker(Process process) { this.process = process; }
        ProcessHandle[] activeOcrTree() {
            process.descendants().forEach(observed::add);
            for (var child : process.children().toList()) {
                for (var grandchild : child.children().toList()) {
                    observed.add(child);
                    observed.add(grandchild);
                    if (child.isAlive() && grandchild.isAlive()) return new ProcessHandle[]{child, grandchild};
                }
            }
            return null;
        }
        @Override public void close() throws Exception {
            process.descendants().forEach(observed::add);
            if (process.isAlive()) process.destroyForcibly();
            for (var handle : observed) if (handle.isAlive()) handle.destroyForcibly();
            process.waitFor(10, TimeUnit.SECONDS);
            await(() -> !process.isAlive() && observed.stream().noneMatch(ProcessHandle::isAlive),
                    Duration.ofSeconds(10), "Test process cleanup incomplete");
        }
    }

    private static void await(BooleanSupplier condition, Duration timeout, String failure) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(50);
        }
        assertTrue(condition.getAsBoolean(), failure);
    }

    private Fixture fixture(int pages) throws Exception {
        assertEquals("docgrid_test", jdbc.queryForObject("SELECT current_database()", String.class));
        assertEquals(0, jdbc.queryForObject("""
                SELECT count(*) FROM docgrid.processing_job WHERE state IN
                    ('QUEUED','RUNNING','RETRY_WAIT','CANCEL_REQUESTED')
                """, Integer.class), "Test queue must be isolated");
        byte[] pdf = scannedPdf(pages);
        var document = uploads.upload(new ByteArrayInputStream(pdf), 1024 * 1024,
                "ocr-" + UUID.randomUUID() + ".pdf", OWNER);
        var refs = jdbc.queryForMap("""
                SELECT o.storage_key,v.document_id FROM docgrid.document_version v
                JOIN docgrid.stored_object o ON o.id=v.object_id WHERE v.id=?
                """, document.versionId());
        String original = (String) refs.get("storage_key");
        try {
            String key = UUID.randomUUID().toString();
            UUID job = jobs.submit(OWNER, key, document.versionId(), "OCR_TEXT").id();
            assertEquals(job, jobs.submit(OWNER, key, document.versionId(), "OCR_TEXT").id());
            return new Fixture(job, (UUID) refs.get("document_id"), original);
        } catch (RuntimeException failure) {
            recovery.deleteObject(r -> r.bucket("docgrid-originals").key(original));
            throw failure;
        }
    }

    private final class Fixture implements AutoCloseable {
        private final UUID job;
        private final UUID document;
        private final String original;
        Fixture(UUID job, UUID document, String original) {
            this.job=job; this.document=document; this.original=original;
        }
        @Override public void close() {
            try {
                for (UUID id : jdbc.queryForList("SELECT id FROM docgrid.job_attempt WHERE job_id=?",
                        UUID.class, job)) {
                    recovery.deleteObject(r -> r.bucket("docgrid-results").key(PublishedResult.keyFor(job, id)));
                }
            } finally {
                recovery.deleteObject(r -> r.bucket("docgrid-originals").key(original));
            }
        }
    }

    private static byte[] scannedPdf(int pages) throws Exception {
        var image = new BufferedImage(1200, 300, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        try {
            graphics.setColor(Color.WHITE); graphics.fillRect(0,0,1200,300);
            graphics.setColor(Color.BLACK); graphics.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 74));
            graphics.drawString("DOCGRID SAMPLE 12345", 35, 165);
        } finally { graphics.dispose(); }
        try (var document = new PDDocument(); var bytes = new ByteArrayOutputStream()) {
            document.getDocumentInformation().setTitle(UUID.randomUUID().toString());
            var picture = LosslessFactory.createFromImage(document, image);
            for (int i=0; i<pages; i++) {
                var page = new PDPage(new PDRectangle(600,150));
                document.addPage(page);
                try (var content = new PDPageContentStream(document, page)) {
                    content.drawImage(picture, 0, 0, 600, 150);
                }
            }
            document.save(bytes);
            return bytes.toByteArray();
        } finally { image.flush(); }
    }
}
