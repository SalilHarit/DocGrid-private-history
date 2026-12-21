package com.codeforgelabs.docgrid;

import com.codeforgelabs.docgrid.identity.LocalDocumentOwner;
import com.codeforgelabs.docgrid.job.application.BoundedJobExecutor;
import com.codeforgelabs.docgrid.job.application.JobScheduling;
import com.codeforgelabs.docgrid.job.application.JobLeaseHeartbeat;
import com.codeforgelabs.docgrid.job.application.JobSubmissionService;
import com.codeforgelabs.docgrid.job.infrastructure.JobLifecycleRepository;
import com.codeforgelabs.docgrid.processing.ExtractionCapacity;
import com.codeforgelabs.docgrid.processing.DocumentProcessor;
import com.codeforgelabs.docgrid.storage.PublishedResult;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import static org.mockito.Mockito.*;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("dev")
@Import(PostgreSqlMigrationTests.ContainerConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS,
        properties = {
            "docgrid.test.suite=automatic-jobs",
            "DOCGRID_DB_RUNTIME_PASSWORD=test",
            "DOCGRID_DB_MIGRATION_PASSWORD=test",
            "DOCGRID_DEV_PASSWORD=local-job-fixture",
            "spring.security.user.name=job-fixture",
            "spring.security.user.password=local-job-fixture",
            "DOCGRID_DEV_SECOND_USER=second-fixture",
            "DOCGRID_DEV_SECOND_PASSWORD=local-second-fixture",
            "docgrid.jobs.enabled=true",
            "docgrid.jobs.workers=2",
            "docgrid.jobs.heartbeat-interval=100ms",
            "docgrid.extraction.slots=2",
            "docgrid.jobs.dispatch-interval=50ms",
            "docgrid.jobs.recovery-interval=100ms"
        })
@Timeout(90)
class AutomaticJobExecutionTests {

    private static final String USER = "job-fixture";

    @TempDir
    static Path temp;

    @DynamicPropertySource
    static void storageDirectory(
            DynamicPropertyRegistry properties) {

        properties.add(
                "docgrid.storage.root",
                () -> root().toString());
    }

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    JobSubmissionService submission;

    @Autowired
    JobLifecycleRepository repository;

    @Autowired
    JobScheduling scheduling;

    @Autowired
    BoundedJobExecutor executor;

    @Autowired
    ExtractionCapacity capacity;

    @Autowired
    JsonMapper json;

    @Test
    void automaticallyProcessesSubmittedJob()
            throws Exception {

        var fixture = createDocument("AUTOMATIC EXTRACTION");

        UUID job = submit(fixture.version());

        awaitState(job, "SUCCEEDED");

        assertResult(job, fixture, "AUTOMATIC EXTRACTION");

        assertThat(attemptCount(job)).isEqualTo(1);

        assertThat(outcomeCount(job, "SUCCEEDED"))
                .isEqualTo(1);

        awaitIdle();

        System.out.println(
                "AUTOMATIC_EXECUTION job=" + job
                + " state=SUCCEEDED attempts=1");
    }

    @Test
    void automaticallyProcessesRequestedVersion()
            throws Exception {

        var fixture = createDocument("ORIGINAL VERSION");

        insertVersion(
                fixture.document(),
                2,
                pdf("NEWER VERSION", true));

        UUID job = submit(fixture.version());

        awaitState(job, "SUCCEEDED");

        assertResult(job, fixture, "ORIGINAL VERSION");

        assertThat(resultText(job))
                .doesNotContain("NEWER VERSION");

        awaitIdle();
    }

    @Test
    void concurrentSubmissionsProduceIsolatedResults()
            throws Exception {

        var first = createDocument("FIRST JOB CONTENT");
        var second = createDocument("SECOND JOB CONTENT");

        var barrier = new CyclicBarrier(2);

        UUID firstJob;
        UUID secondJob;

        try (var callers = Executors.newFixedThreadPool(2)) {

            var a = callers.submit(() -> {

                barrier.await(5, TimeUnit.SECONDS);

                return submit(first.version());
            });

            var b = callers.submit(() -> {

                barrier.await(5, TimeUnit.SECONDS);

                return submit(second.version());
            });

            firstJob = a.get(15, TimeUnit.SECONDS);
            secondJob = b.get(15, TimeUnit.SECONDS);
        }

        assertThat(firstJob).isNotEqualTo(secondJob);

        awaitState(firstJob, "SUCCEEDED");
        awaitState(secondJob, "SUCCEEDED");

        assertResult(firstJob, first, "FIRST JOB CONTENT");

        assertResult(secondJob, second, "SECOND JOB CONTENT");

        assertThat(resultKey(firstJob))
                .isNotEqualTo(resultKey(secondJob));

        assertThat(attemptCount(firstJob)).isEqualTo(1);
        assertThat(attemptCount(secondJob)).isEqualTo(1);

        awaitIdle();

        System.out.println(
                "AUTOMATIC_ISOLATION jobs=2 results=2");
    }

    @Test
    void automaticallyRecoversExpiredAttempt()
            throws Exception {

        var fixture = createDocument("RECOVERED CONTENT");

        UUID job = UUID.randomUUID();
        UUID expiredToken = UUID.randomUUID();

        // Seed a consistent expired attempt atomically.
        // The dispatcher must never observe a partially seeded job.
        try (var connection =
                     jdbc.getDataSource().getConnection()) {

            assertThat(connection.getCatalog())
                    .isEqualTo("docgrid_test");

            connection.setAutoCommit(false);

            try {

                try (var statement =
                             connection.prepareStatement("""
                    INSERT INTO docgrid.processing_job
                        (id, document_id, version_id,
                         workspace_id, owner_id,
                         type, processor_version,
                         state, attempt_count,
                         lease_token, lease_until)
                    VALUES (?, ?, ?, ?, ?,
                            'EXTRACT_TEXT', 'native-pdf-v1',
                            'RUNNING', 1, ?,
                            clock_timestamp() - interval '1 second')
                    """)) {

                    statement.setObject(1, job);
                    statement.setObject(2, fixture.document());
                    statement.setObject(3, fixture.version());
                    statement.setObject(4, fixture.workspace());
                    statement.setObject(5, fixture.owner());
                    statement.setObject(6, expiredToken);

                    assertThat(statement.executeUpdate())
                            .isEqualTo(1);
                }

                try (var statement =
                             connection.prepareStatement("""
                    INSERT INTO docgrid.job_attempt
                        (id, job_id, attempt_no, worker_id)
                    VALUES (?, ?, 1, 'expired-fixture-worker')
                    """)) {

                    statement.setObject(1, expiredToken);
                    statement.setObject(2, job);

                    assertThat(statement.executeUpdate())
                            .isEqualTo(1);
                }

                connection.commit();

            } catch (Exception | AssertionError failure) {

                connection.rollback();

                throw failure;
            }
        }

        awaitState(job, "SUCCEEDED");

        assertThat(attemptCount(job)).isEqualTo(2);

        assertThat(outcomeCount(job, "EXPIRED"))
                .isEqualTo(1);

        assertThat(outcomeCount(job, "SUCCEEDED"))
                .isEqualTo(1);

        assertThat(repository.complete(
                job, expiredToken, new PublishedResult(
                        PublishedResult.keyFor(job, expiredToken), 100, "a".repeat(64))))
                .isFalse();

        assertResult(job, fixture, "RECOVERED CONTENT");

        assertThat(resultKey(job))
                .doesNotContain(expiredToken.toString());

        awaitIdle();

        System.out.println(
                "AUTOMATIC_RECOVERY job=" + job
                + " expired=1 succeeded=1");
    }

    @Test
    void corruptedOriginalFailsPermanentlyWithoutPublishingResult()
            throws Exception {

        awaitIdle();

        byte[] original = pdf("INTEGRITY FIXTURE", true);
        var fixture = createDocument(original);

        String storageKey = jdbc.queryForObject("""
                SELECT o.storage_key
                FROM docgrid.document_version v
                JOIN docgrid.stored_object o
                    ON o.id = v.object_id
                WHERE v.id = ?
                """, String.class, fixture.version());

        Path stored = root().resolve(storageKey);

        assertThat(Files.readAllBytes(stored))
                .isEqualTo(original);

        byte[] corrupted = original.clone();
        corrupted[corrupted.length / 2] ^= 1;

        Files.write(stored, corrupted);

        assertThat(Files.size(stored))
                .isEqualTo(original.length);

        assertThat(MessageDigest.getInstance("SHA-256")
                .digest(corrupted))
                .isNotEqualTo(MessageDigest.getInstance("SHA-256")
                        .digest(original));

        UUID job = submit(fixture.version());

        awaitState(job, "FAILED");

        assertThat(attemptCount(job)).isEqualTo(1);
        assertThat(outcomeCount(job, "FAILED")).isEqualTo(1);

        assertThat(jdbc.queryForObject("""
                SELECT error_code
                FROM docgrid.processing_job
                WHERE id = ?
                """, String.class, job))
                .isEqualTo("CONTENT_INTEGRITY_FAILURE");

        assertThat(resultKey(job)).isNull();
        assertThat(jdbc.queryForObject("""
                SELECT result_sha256 IS NULL AND result_size_bytes IS NULL
                FROM docgrid.processing_job WHERE id = ?
                """, Boolean.class, job)).isTrue();
        assertThat(leaseUntil(job)).isNull();

        assertThat(jdbc.queryForObject("""
                SELECT lease_token
                FROM docgrid.processing_job
                WHERE id = ?
                """, UUID.class, job)).isNull();

        awaitIdle();

        Path resultDirectory = root()
                .resolve("job-results")
                .resolve(job.toString());

        assertThat(Files.exists(resultDirectory)).isFalse();

        UUID completedToken = jdbc.queryForObject("""
                SELECT id
                FROM docgrid.job_attempt
                WHERE job_id = ?
                """, UUID.class, job);

        assertThat(repository.fail(
                job, completedToken, "STORAGE_UNAVAILABLE", true))
                .isFalse();

        assertThat(state(job)).isEqualTo("FAILED");
        assertThat(attemptCount(job)).isEqualTo(1);

        assertThat(jdbc.queryForObject("""
                SELECT error_code
                FROM docgrid.processing_job
                WHERE id = ?
                """, String.class, job))
                .isEqualTo("CONTENT_INTEGRITY_FAILURE");

        assertThat(Files.readAllBytes(stored))
                .isEqualTo(corrupted);

        System.out.println(
                "INTEGRITY_FAILURE_VERIFIED job=" + job
                + " state=FAILED attempts=1"
                + " result=absent"
                + " staleFailure=rejected"
                + " capacity=restored");
    }

    @Test
    void permanentPdfFailureDoesNotRetry()
            throws Exception {

        var fixture = createDocument(pdf("", false));

        UUID job = submit(fixture.version());

        awaitState(job, "FAILED");

        assertThat(attemptCount(job)).isEqualTo(1);

        assertThat(outcomeCount(job, "FAILED"))
                .isEqualTo(1);

        assertThat(jdbc.queryForObject("""
                SELECT error_code
                FROM docgrid.processing_job
                WHERE id = ?
                """, String.class, job))
                .isEqualTo("INVALID_PDF");

        assertThat(resultKey(job)).isNull();

        awaitIdle();
    }

    @Autowired
    JobLeaseHeartbeat heartbeat;

    @Test
    void periodicallyRenewsActualPostgresLease()
            throws Exception {

        awaitIdle();

        var fixture = createDocument("HEARTBEAT FIXTURE");

        // Occupy extraction capacity so automatic dispatch
        // cannot claim the fixture before the test does.
        try (var first = reserveExtractionCapacity();
             var second = reserveExtractionCapacity()) {

            UUID job = submit(fixture.version());

            var claim = repository.claimNext(
                    "heartbeat-integration-fixture")
                    .orElseThrow();

            assertThat(claim.jobId()).isEqualTo(job);

            var initialLease = leaseUntil(job);

            try (var registration = heartbeat.register(claim)) {

                await(Duration.ofSeconds(10), () ->
                        leaseUntil(job).isAfter(initialLease),
                        "First PostgreSQL lease renewal");

                var renewedLease = leaseUntil(job);

                await(Duration.ofSeconds(10), () ->
                        leaseUntil(job).isAfter(renewedLease),
                        "Second PostgreSQL lease renewal");

                assertThat(registration.leaseLost())
                        .isFalse();

                assertThat(state(job)).isEqualTo("RUNNING");

                assertThat(attemptCount(job)).isEqualTo(1);

                assertThat(jdbc.queryForObject("""
                        SELECT lease_token
                        FROM docgrid.processing_job
                        WHERE id = ?
                        """, UUID.class, job))
                        .isEqualTo(claim.leaseToken());

                System.out.println(
                        "POSTGRES_HEARTBEAT job=" + job
                        + " initial=" + initialLease
                        + " renewed=" + leaseUntil(job));

                assertThat(repository.cancel(
                        job,
                        fixture.workspace(),
                        fixture.owner()).name())
                        .isEqualTo("REQUESTED");

                await(Duration.ofSeconds(10),
                        registration::leaseLost,
                        "Heartbeat observes cancellation");

                assertThat(repository.acknowledgeCancellation(
                        job, claim.leaseToken()))
                        .isTrue();

                assertThat(state(job))
                        .isEqualTo("CANCELLED");

                assertThat(leaseUntil(job)).isNull();

                assertThat(outcomeCount(job, "CANCELLED"))
                        .isEqualTo(1);

                System.out.println(
                        "POSTGRES_HEARTBEAT_CANCELLED job="
                        + job);
            }
        }

        awaitIdle();
    }

    private java.time.OffsetDateTime leaseUntil(UUID job) {

        return jdbc.queryForObject("""
                SELECT lease_until
                FROM docgrid.processing_job
                WHERE id = ?
                """, java.time.OffsetDateTime.class, job);
    }

    @MockitoSpyBean
    DocumentProcessor processor;

    @Test
    void boundedWorkersOverlapAndPreserveLeases()
            throws Exception {

        awaitIdle();

        var first = createDocument("CONTENTION FIRST");
        var second = createDocument("CONTENTION SECOND");
        var third = createDocument("CONTENTION THIRD");

        var firstTwoEntered = new CountDownLatch(2);
        var thirdEntered = new CountDownLatch(1);

        var release = new Semaphore(0);

        var entered = new AtomicInteger();
        var active = new AtomicInteger();
        var peak = new AtomicInteger();

        doAnswer(invocation -> {

            int current = active.incrementAndGet();

            peak.accumulateAndGet(current, Math::max);

            int sequence = entered.incrementAndGet();

            try {

                if (sequence <= 2) {

                    firstTwoEntered.countDown();

                } else if (sequence == 3) {

                    thirdEntered.countDown();
                }

                if (!release.tryAcquire(
                        30, TimeUnit.SECONDS)) {

                    throw new java.io.IOException(
                            "Contention fixture timed out");
                }

                return invocation.callRealMethod();

            } finally {

                active.decrementAndGet();
            }

        }).when(processor).process(
                any(Path.class),
                any(DocumentProcessor.Limits.class));

        try {

            UUID firstJob = submit(first.version());
            UUID secondJob = submit(second.version());

            assertThat(firstTwoEntered.await(
                    10, TimeUnit.SECONDS)).isTrue();

            assertThat(active.get()).isEqualTo(2);
            assertThat(peak.get()).isEqualTo(2);

            assertThat(state(firstJob)).isEqualTo("RUNNING");
            assertThat(state(secondJob)).isEqualTo("RUNNING");

            assertThat(executor.availableWorkerSlots())
                    .isZero();

            assertThat(capacity.availablePermits())
                    .isZero();

            UUID thirdJob = submit(third.version());

            var firstLease = leaseUntil(firstJob);
            var secondLease = leaseUntil(secondJob);

            await(Duration.ofSeconds(10), () ->
                    leaseUntil(firstJob).isAfter(firstLease)
                    && leaseUntil(secondJob).isAfter(secondLease),
                    "Both blocked workers renew database leases");

            assertThat(state(thirdJob)).isEqualTo("QUEUED");

            assertThat(attemptCount(thirdJob)).isZero();

            assertThat(entered.get()).isEqualTo(2);

            assertThat(thirdEntered.getCount()).isEqualTo(1);

            System.out.println(
                    "PIPELINE_SATURATION active=2 queued=1"
                    + " workerPermits=0 extractionPermits=0");

            System.out.println(
                    "PIPELINE_HEARTBEATS renewed=2"
                    + " whileProcessingBlocked=true");

            // Release exactly one processing operation.
            release.release();

            assertThat(thirdEntered.await(
                    15, TimeUnit.SECONDS)).isTrue();

            assertThat(state(thirdJob)).isEqualTo("RUNNING");

            assertThat(active.get()).isEqualTo(2);

            assertThat(peak.get()).isEqualTo(2);

            System.out.println(
                    "PIPELINE_HANDOFF thirdJob=RUNNING peak=2");

            // Allow the remaining two operations to finish.
            release.release(2);

            awaitState(firstJob, "SUCCEEDED");
            awaitState(secondJob, "SUCCEEDED");
            awaitState(thirdJob, "SUCCEEDED");

            assertResult(firstJob, first, "CONTENTION FIRST");
            assertResult(secondJob, second, "CONTENTION SECOND");
            assertResult(thirdJob, third, "CONTENTION THIRD");

            assertThat(attemptCount(firstJob)).isEqualTo(1);
            assertThat(attemptCount(secondJob)).isEqualTo(1);
            assertThat(attemptCount(thirdJob)).isEqualTo(1);

            assertThat(entered.get()).isEqualTo(3);
            assertThat(active.get()).isZero();
            assertThat(peak.get()).isEqualTo(2);

            assertThat(java.util.Set.of(
                    resultKey(firstJob),
                    resultKey(secondJob),
                    resultKey(thirdJob)))
                    .hasSize(3);

            awaitIdle();

            System.out.println(
                    "PIPELINE_CONTENTION jobs=3"
                    + " succeeded=3 peak=2"
                    + " attempts=3"
                    + " workerPermits="
                    + executor.availableWorkerSlots()
                    + " extractionPermits="
                    + capacity.availablePermits());

        } finally {

            // Prevent stranded workers if an assertion fails.
            release.release(3);
        }
    }

    @Autowired
    com.codeforgelabs.docgrid.job.application.JobCancellationService cancellation;

    @Test
    void cancellationDuringActiveProcessingPreventsResult()
            throws Exception {

        awaitIdle();

        var fixture = createDocument("CANCEL ACTIVE PROCESSING");

        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var processed = new AtomicInteger();

        doAnswer(invocation -> {

            entered.countDown();

            if (!release.await(30, TimeUnit.SECONDS)) {

                throw new java.io.IOException(
                        "Cancellation fixture timed out");
            }

            var result = invocation.callRealMethod();

            processed.incrementAndGet();

            return result;

        }).when(processor).process(
                any(Path.class),
                any(DocumentProcessor.Limits.class));

        try {

            UUID job = submit(fixture.version());

            assertThat(entered.await(
                    10, TimeUnit.SECONDS)).isTrue();

            assertThat(state(job)).isEqualTo("RUNNING");

            UUID lease = jdbc.queryForObject("""
                    SELECT lease_token
                    FROM docgrid.processing_job
                    WHERE id = ?
                    """, UUID.class, job);

            assertThat(lease).isNotNull();

            var result = cancellation.cancel(USER, job);

            assertThat(result.state().name())
                    .isEqualTo("CANCEL_REQUESTED");

            assertThat(state(job))
                    .isEqualTo("CANCEL_REQUESTED");

            assertThat(processed.get()).isZero();

            assertThat(executor.availableWorkerSlots())
                    .isEqualTo(1);

            assertThat(capacity.availablePermits())
                    .isEqualTo(1);

            System.out.println(
                    "ACTIVE_CANCEL job=" + job
                    + " state=CANCEL_REQUESTED"
                    + " processorBlocked=true");

            release.countDown();

            awaitState(job, "CANCELLED");

            awaitIdle();

            assertThat(processed.get()).isEqualTo(1);

            assertThat(attemptCount(job)).isEqualTo(1);

            assertThat(outcomeCount(job, "CANCELLED"))
                    .isEqualTo(1);

            assertThat(outcomeCount(job, "SUCCEEDED"))
                    .isZero();

            assertThat(resultKey(job)).isNull();

            assertThat(leaseUntil(job)).isNull();

            assertThat(jdbc.queryForObject("""
                    SELECT lease_token
                    FROM docgrid.processing_job
                    WHERE id = ?
                    """, UUID.class, job))
                    .isNull();

            assertThat(repository.complete(
                    job, lease, new PublishedResult(
                        PublishedResult.keyFor(job, lease), 100, "a".repeat(64))))
                    .isFalse();

            // Automatic dispatch may transiently reserve capacity.
            awaitIdle();

            System.out.println(
                    "ACTIVE_CANCEL_COMPLETE job=" + job
                    + " state=CANCELLED"
                    + " attempts=1"
                    + " resultKey=null"
                    + " staleCompletion=rejected"
                    + " workerPermits="
                    + executor.availableWorkerSlots()
                    + " extractionPermits="
                    + capacity.availablePermits());

        } finally {

            release.countDown();
        }
    }

    private UUID submit(UUID version) {

        return submission.submit(
                USER,
                UUID.randomUUID().toString(),
                version,
                "EXTRACT_TEXT").id();
    }

    private Fixture createDocument(String text)
            throws Exception {

        return createDocument(pdf(text, true));
    }

    private Fixture createDocument(byte[] bytes)
            throws Exception {

        assertThat(jdbc.queryForObject(
                "SELECT current_database()", String.class))
                .isEqualTo("docgrid_test");

        var owner = LocalDocumentOwner.fromUsername(USER);

        UUID document = UUID.randomUUID();

        jdbc.update("""
                INSERT INTO docgrid.document
                    (id, workspace_id, owner_id,
                     title, created_at)
                VALUES (?, ?, ?, 'Automatic job fixture', now())
                """,
                document,
                owner.workspaceId(),
                owner.ownerId());

        UUID version = insertVersion(document, 1, bytes);

        return new Fixture(
                document,
                version,
                owner.workspaceId(),
                owner.ownerId());
    }

    private UUID insertVersion(
            UUID document,
            int number,
            byte[] bytes) throws Exception {

        UUID object = UUID.randomUUID();
        UUID version = UUID.randomUUID();

        Path directory = root().resolve(object.toString());

        Files.createDirectories(directory);

        Files.write(
                directory.resolve("original.pdf"),
                bytes,
                java.nio.file.StandardOpenOption.CREATE_NEW);

        byte[] digest = MessageDigest
                .getInstance("SHA-256")
                .digest(bytes);

        jdbc.update("""
                INSERT INTO docgrid.stored_object
                    (id, storage_key, sha256,
                     size_bytes, created_at)
                VALUES (?, ?, ?, ?, now())
                """,
                object,
                object + "/original.pdf",
                digest,
                (long) bytes.length);

        jdbc.update("""
                INSERT INTO docgrid.document_version
                    (id, document_id, version_no,
                     object_id, media_type,
                     duplicate_detected_at_upload)
                VALUES (?, ?, ?, ?, 'application/pdf', false)
                """,
                version, document, number, object);

        return version;
    }

    private static byte[] pdf(
            String text,
            boolean includePage) throws Exception {

        try (var document = new PDDocument();
             var output = new ByteArrayOutputStream()) {

            document.getDocumentInformation()
                    .setTitle(UUID.randomUUID().toString());

            if (includePage) {

                var page = new PDPage();

                document.addPage(page);

                try (var content =
                             new PDPageContentStream(
                                     document, page)) {

                    content.beginText();

                    content.setFont(
                            new PDType1Font(
                                    Standard14Fonts.FontName.HELVETICA),
                            12);

                    content.newLineAtOffset(50, 700);
                    content.showText(text);
                    content.endText();
                }
            }

            document.save(output);

            return output.toByteArray();
        }
    }

    private void assertResult(
            UUID job,
            Fixture fixture,
            String expectedText) throws Exception {

        UUID token = jdbc.queryForObject("""
                SELECT id
                FROM docgrid.job_attempt
                WHERE job_id = ?
                  AND outcome = 'SUCCEEDED'
                """, UUID.class, job);

        String key = resultKey(job);

        assertThat(key).isEqualTo(
                "job-results/" + job
                + "/" + token + "/result.json");

        Path path = root().resolve(key).normalize();

        assertThat(path.startsWith(root())).isTrue();
        assertThat(Files.isRegularFile(path)).isTrue();

        byte[] bytes = Files.readAllBytes(path);
        assertThat(jdbc.queryForObject("""
                SELECT result_size_bytes
                FROM docgrid.processing_job WHERE id = ?
                """, Long.class, job)).isEqualTo((long) bytes.length);

        assertThat(jdbc.queryForObject("""
                SELECT encode(result_sha256, 'hex')
                FROM docgrid.processing_job WHERE id = ?
                """, String.class, job)).isEqualTo(
                        java.util.HexFormat.of().formatHex(
                                MessageDigest.getInstance("SHA-256").digest(bytes)));

        assertThat(jdbc.queryForObject("""
                SELECT result_integrity_version
                FROM docgrid.processing_job WHERE id = ?
                """, Integer.class, job)).isEqualTo(1);

        var result = json.readTree(bytes);

        assertThat(result.path("schemaVersion").asInt())
                .isEqualTo(1);

        assertThat(result.path("jobId").asString())
                .isEqualTo(job.toString());

        assertThat(result.path("leaseToken").asString())
                .isEqualTo(token.toString());

        assertThat(result.path("documentId").asString())
                .isEqualTo(fixture.document().toString());

        assertThat(result.path("outcome").asString())
                .isEqualTo("EXTRACTED");

        assertThat(result.path("text").asString().strip())
                .isEqualTo(expectedText);

        assertThat(jdbc.queryForObject("""
                SELECT version_id
                FROM docgrid.processing_job
                WHERE id = ?
                """, UUID.class, job))
                .isEqualTo(fixture.version());

        assertThat(jdbc.queryForObject("""
                SELECT lease_token IS NULL
                       AND lease_until IS NULL
                FROM docgrid.processing_job
                WHERE id = ?
                """, Boolean.class, job))
                .isTrue();
    }

    private String resultText(UUID job) throws Exception {

        return json.readTree(
                Files.readAllBytes(
                        root().resolve(resultKey(job))))
                .path("text").asString();
    }

    private String resultKey(UUID job) {

        return jdbc.queryForObject("""
                SELECT result_key
                FROM docgrid.processing_job
                WHERE id = ?
                """, String.class, job);
    }

    private int attemptCount(UUID job) {

        return jdbc.queryForObject("""
                SELECT attempt_count
                FROM docgrid.processing_job
                WHERE id = ?
                """, Integer.class, job);
    }

    private long outcomeCount(UUID job, String outcome) {

        return jdbc.queryForObject("""
                SELECT count(*)
                FROM docgrid.job_attempt
                WHERE job_id = ? AND outcome = ?
                """, Long.class, job, outcome);
    }

    private String state(UUID job) {

        return jdbc.queryForObject("""
                SELECT state
                FROM docgrid.processing_job
                WHERE id = ?
                """, String.class, job);
    }

    private void awaitState(UUID job, String expected)
            throws Exception {

        await(Duration.ofSeconds(45), () -> {

            String current = state(job);

            if ("FAILED".equals(current)
                    || "CANCELLED".equals(current)
                    || "SUCCEEDED".equals(current)) {

                assertThat(current)
                        .as("Terminal state for job %s", job)
                        .isEqualTo(expected);
            }

            return expected.equals(current);
        }, "Job " + job + " expected " + expected);
    }

    private ExtractionCapacity.Reservation reserveExtractionCapacity()
            throws InterruptedException {

        long deadline = System.nanoTime()
                + Duration.ofSeconds(10).toNanos();

        while (true) {

            var reservation = capacity.tryReserve();

            if (reservation.isPresent()) {
                return reservation.orElseThrow();
            }

            if (System.nanoTime() >= deadline) {
                throw new AssertionError(
                        "Timed out acquiring extraction capacity"
                        + "; available=" + capacity.availablePermits()
                        + "; limit=" + capacity.limit()
                        + "; workerSlots="
                        + executor.availableWorkerSlots());
            }

            Thread.sleep(10);
        }
    }

    private void awaitIdle() throws Exception {

        await(Duration.ofSeconds(10), () ->
                executor.availableWorkerSlots() == executor.limit()
                && capacity.availablePermits() == capacity.limit(),
                "Worker and extraction capacity restoration");
    }

    private static void await(
            Duration timeout,
            BooleanSupplier condition,
            String description) throws Exception {

        long deadline =
                System.nanoTime() + timeout.toNanos();

        while (!condition.getAsBoolean()) {

            if (System.nanoTime() >= deadline) {

                throw new AssertionError(
                        "Timed out: " + description);
            }

            Thread.sleep(25);
        }
    }

    private static Path root() {

        return temp.resolve("automatic-job-objects");
    }

    private record Fixture(
            UUID document,
            UUID version,
            UUID workspace,
            UUID owner) {}
}
