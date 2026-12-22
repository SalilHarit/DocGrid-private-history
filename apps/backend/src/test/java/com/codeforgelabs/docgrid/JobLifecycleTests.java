package com.codeforgelabs.docgrid;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.codeforgelabs.docgrid.job.infrastructure.JobLifecycleRepository;
import com.codeforgelabs.docgrid.job.application.JobClaim;
import com.codeforgelabs.docgrid.processing.ProcessingFailure;
import com.codeforgelabs.docgrid.processing.ProcessingFailure.Code;
import com.codeforgelabs.docgrid.storage.PublishedResult;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS,
        properties = {
            "docgrid.test.suite=job-lifecycle",
            "DOCGRID_DB_RUNTIME_PASSWORD=test",
            "DOCGRID_DB_MIGRATION_PASSWORD=test",
            "DOCGRID_DEV_PASSWORD=local-lifecycle-fixture",
            "spring.security.user.name=lifecycle-fixture",
            "spring.security.user.password=local-lifecycle-fixture",
            "DOCGRID_DEV_SECOND_USER=second-fixture",
            "DOCGRID_DEV_SECOND_PASSWORD=local-second-fixture"
        })
@ActiveProfiles("dev")
@Import(PostgreSqlMigrationTests.ContainerConfiguration.class)
class JobLifecycleTests {

    @org.junit.jupiter.api.io.TempDir
    static java.nio.file.Path temp;

    @org.springframework.test.context.DynamicPropertySource
    static void storageDirectory(
            org.springframework.test.context.DynamicPropertyRegistry properties) {
        properties.add("docgrid.storage.root",
                () -> temp.resolve("uploads").toString());
    }

    @org.junit.jupiter.api.BeforeEach
    void resetJobFixtures() {
        assertThat(jdbc.queryForObject(
                "SELECT current_database()", String.class))
                .isEqualTo("docgrid_test");

        jdbc.execute("""
                TRUNCATE TABLE
                    docgrid.idempotency_record,
                    docgrid.job_attempt,
                    docgrid.processing_job
                """);
    }

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    JobLifecycleRepository repository;

    @Test
    @Timeout(30)
    void concurrentClaimantsCannotOwnTheSameJob()
            throws Exception {

        UUID job = createJob();

        var results = compete(2);

        var claims = results.stream()
                .flatMap(Optional::stream)
                .toList();

        assertThat(claims).hasSize(1);

        JobClaim claim = claims.getFirst();

        assertThat(claim.jobId()).isEqualTo(job);
        assertThat(claim.attemptNumber()).isEqualTo(1);

        assertThat(jdbc.queryForObject("""
                SELECT count(*)
                FROM docgrid.job_attempt
                WHERE job_id = ?
                """, Long.class, job)).isEqualTo(1L);

        assertThat(jdbc.queryForObject("""
                SELECT lease_token
                FROM docgrid.processing_job
                WHERE id = ?
                """, UUID.class, job))
                .isEqualTo(claim.leaseToken());
    }

    @Test
    @Timeout(30)
    void concurrentWorkersClaimDistinctJobs()
            throws Exception {

        var expected = new HashSet<UUID>();

        for (int i = 0; i < 8; i++) {
            expected.add(createJob());
        }

        var claims = compete(8).stream()
                .flatMap(Optional::stream)
                .toList();

        assertThat(claims).hasSize(8);

        assertThat(claims)
                .extracting(JobClaim::jobId)
                .containsExactlyInAnyOrderElementsOf(expected);

        assertThat(claims)
                .extracting(JobClaim::leaseToken)
                .doesNotHaveDuplicates();
    }

    @Test
    void heartbeatRequiresCurrentUnexpiredLease() {

        UUID job = createJob();

        JobClaim claim = repository.claimNext("heartbeat-worker")
                .orElseThrow();

        assertThat(claim.jobId()).isEqualTo(job);

        jdbc.update("""
                UPDATE docgrid.processing_job
                SET lease_until = clock_timestamp()
                    + interval '10 seconds'
                WHERE id = ?
                """, job);

        assertThat(repository.heartbeat(
                job, UUID.randomUUID())).isFalse();

        assertThat(repository.heartbeat(
                job, claim.leaseToken())).isTrue();

        assertThat(jdbc.queryForObject("""
                SELECT lease_until >
                    clock_timestamp() + interval '30 seconds'
                FROM docgrid.processing_job
                WHERE id = ?
                """, Boolean.class, job)).isTrue();

        jdbc.update("""
                UPDATE docgrid.processing_job
                SET lease_until = clock_timestamp()
                    - interval '1 second'
                WHERE id = ?
                """, job);

        assertThat(repository.heartbeat(
                job, claim.leaseToken())).isFalse();
    }

    @Test
    void futureRetryIsNotClaimed() {

        UUID job = createJob();

        jdbc.update("""
                UPDATE docgrid.processing_job
                SET state = 'RETRY_WAIT',
                    attempt_count = 1,
                    next_run_at = clock_timestamp()
                        + interval '1 day'
                WHERE id = ?
                """, job);

        assertThat(repository.claimNext("retry-worker"))
                .isEmpty();
    }

    private java.util.List<Optional<JobClaim>> compete(
            int workers) throws Exception {

        var barrier = new CyclicBarrier(workers);

        try (var executor =
                     Executors.newFixedThreadPool(workers)) {

            var futures =
                    new ArrayList<Future<Optional<JobClaim>>>();

            for (int i = 0; i < workers; i++) {

                String worker = "worker-" + i;

                futures.add(executor.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return repository.claimNext(worker);
                }));
            }

            var results =
                    new ArrayList<Optional<JobClaim>>();

            for (var future : futures) {
                results.add(
                        future.get(15, TimeUnit.SECONDS));
            }

            return results;
        }
    }

    @Autowired
    javax.sql.DataSource dataSource;

    @Test
    @Timeout(20)
    void skipsExplicitlyLockedJob() throws Exception {

        UUID job = createJob();

        try (var connection = dataSource.getConnection()) {

            connection.setAutoCommit(false);

            try {
                try (var statement = connection.prepareStatement("""
                        SELECT id
                        FROM docgrid.processing_job
                        WHERE id = ?
                        FOR UPDATE
                        """)) {

                    statement.setObject(1, job);

                    try (var rows = statement.executeQuery()) {
                        assertThat(rows.next()).isTrue();
                    }
                }

                try (var executor =
                             Executors.newSingleThreadExecutor()) {

                    var future = executor.submit(
                            () -> repository.claimNext(
                                    "competing-worker"));

                    assertThat(future.get(
                            2, TimeUnit.SECONDS)).isEmpty();
                }

            } finally {
                connection.rollback();
            }
        }

        assertThat(repository.claimNext("unblocked-worker"))
                .isPresent()
                .get()
                .extracting(JobClaim::jobId)
                .isEqualTo(job);
    }

    @Test
    void rollsBackClaimWhenAttemptInsertionFails() {

        UUID job = createJob();
        UUID conflictingAttempt = UUID.randomUUID();

        // Deliberately inconsistent fixture to force
        // a uniqueness violation during attempt insertion.
        jdbc.update("""
                INSERT INTO docgrid.job_attempt
                    (id, job_id, attempt_no, worker_id)
                VALUES (?, ?, 1, 'conflicting-fixture')
                """, conflictingAttempt, job);

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> repository.claimNext("rollback-worker"))
                .isInstanceOf(
                        org.springframework.dao.DuplicateKeyException.class);

        assertThat(jdbc.queryForObject("""
                SELECT state
                FROM docgrid.processing_job
                WHERE id = ?
                """, String.class, job))
                .isEqualTo("QUEUED");

        assertThat(jdbc.queryForObject("""
                SELECT attempt_count
                FROM docgrid.processing_job
                WHERE id = ?
                """, Integer.class, job))
                .isZero();

        assertThat(jdbc.queryForObject("""
                SELECT lease_token IS NULL
                   AND lease_until IS NULL
                FROM docgrid.processing_job
                WHERE id = ?
                """, Boolean.class, job))
                .isTrue();

        assertThat(jdbc.queryForObject("""
                SELECT count(*)
                FROM docgrid.job_attempt
                WHERE job_id = ?
                """, Long.class, job))
                .isEqualTo(1L);
    }

    @Test
    void exhaustedJobIsNotClaimed() {

        UUID job = createJob();

        jdbc.update("""
                UPDATE docgrid.processing_job
                SET state = 'RETRY_WAIT',
                    attempt_count = max_attempts,
                    next_run_at = clock_timestamp()
                        - interval '1 second'
                WHERE id = ?
                """, job);

        assertThat(repository.claimNext("exhausted-worker"))
                .isEmpty();
    }

    @Test
    void defaultNativeClaimNeverConsumesQueuedOcrJob() {
        UUID nativeJob = createJob();
        UUID ocrJob = createOcrJob(nativeJob);
        assertThat(repository.claimNext("native-worker").orElseThrow().jobId())
                .isEqualTo(nativeJob);
        assertThat(repository.claimNext("native-worker")).isEmpty();
        assertThat(jdbc.queryForObject("""
                SELECT attempt_count FROM docgrid.processing_job WHERE id = ?
                """, Integer.class, ocrJob)).isZero();
        assertThat(repository.claimNext("ocr-worker", java.util.Set.of("ocr-pdf-v1"))
                .orElseThrow().jobId()).isEqualTo(ocrJob);
    }

    @Test
    void explicitOcrOnlyClaimSkipsNativeJob() {
        UUID nativeJob = createJob();
        UUID ocrJob = createOcrJob(nativeJob);
        assertThat(repository.claimNext("ocr-only", java.util.Set.of("ocr-pdf-v1"))
                .orElseThrow().jobId()).isEqualTo(ocrJob);
        assertThat(repository.claimNext("ocr-only", java.util.Set.of("ocr-pdf-v1")))
                .isEmpty();
        assertThat(repository.claimNext("dual", java.util.Set.of("native-pdf-v1", "ocr-pdf-v1"))
                .orElseThrow().jobId()).isEqualTo(nativeJob);
    }

    @Test
    void rejectsUnknownProcessorCapabilitiesBeforeClaiming() {
        UUID job = createJob();
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> repository.claimNext("invalid", java.util.Set.of("unknown")))
                .isInstanceOf(org.springframework.dao.InvalidDataAccessApiUsageException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported processor capabilities");
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> repository.claimNext("invalid", java.util.Set.of()))
                .isInstanceOf(org.springframework.dao.InvalidDataAccessApiUsageException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported processor capabilities");
        assertThat(repository.claimNext("native-worker").orElseThrow().jobId())
                .isEqualTo(job);
    }

    private UUID createOcrJob(UUID nativeJob) {
        UUID id = UUID.randomUUID();
        assertThat(jdbc.update("""
                INSERT INTO docgrid.processing_job
                    (id, document_id, version_id, workspace_id, owner_id, type, processor_version)
                SELECT ?, document_id, version_id, workspace_id, owner_id, 'OCR_TEXT', 'ocr-pdf-v1'
                FROM docgrid.processing_job WHERE id = ?
                """, id, nativeJob)).isEqualTo(1);
        return id;
    }

    @Test
    void emptyQueueReturnsNoClaim() {
        assertThat(repository.claimNext("idle-worker"))
                .isEmpty();
    }

    @Test
    void completesCurrentAttempt() {

        var claim = newClaim();
        String key = resultKey(claim);

        assertThat(repository.complete(
                claim.jobId(), claim.leaseToken(), descriptorFor(claim)))
                .isTrue();

        assertState(claim.jobId(), "SUCCEEDED");
        assertOutcome(claim, "SUCCEEDED");
        assertLeaseCleared(claim.jobId());

        assertThat(jdbc.queryForObject("""
                SELECT result_key
                FROM docgrid.processing_job
                WHERE id = ?
                """, String.class, claim.jobId()))
                .isEqualTo(key);

        assertThat(jdbc.queryForObject("""
                SELECT encode(result_sha256, 'hex')
                FROM docgrid.processing_job WHERE id = ?
                """, String.class, claim.jobId()))
                .isEqualTo(descriptorFor(claim).sha256());
        assertThat(jdbc.queryForObject("""
                SELECT result_size_bytes
                FROM docgrid.processing_job WHERE id = ?
                """, Long.class, claim.jobId()))
                .isEqualTo(descriptorFor(claim).sizeBytes());
        assertThat(jdbc.queryForObject("""
                SELECT result_integrity_version
                FROM docgrid.processing_job WHERE id = ?
                """, Integer.class, claim.jobId())).isEqualTo(1);

        assertThat(repository.complete(
                claim.jobId(), claim.leaseToken(), descriptorFor(claim)))
                .isFalse();
    }

    @Test
    void completionCreatesExactlyOneUnpublishedEventWithResultMetadata() {
        var claim = newClaim();
        var result = descriptorFor(claim);
        assertThat(repository.complete(claim.jobId(), claim.leaseToken(), result)).isTrue();
        assertThat(repository.complete(claim.jobId(), claim.leaseToken(), result)).isFalse();

        assertThat(outboxCount(claim.jobId())).isEqualTo(1L);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM docgrid.outbox_event
                WHERE aggregate_id = ?
                  AND aggregate_version = 1 AND type = 'JobCompleted'
                  AND schema_version = 1 AND producer = 'docgrid-job'
                  AND correlation_id = ? AND published_at IS NULL
                  AND payload->>'jobId' = ?
                  AND payload->>'documentId' = ?
                  AND payload->>'versionId' = ?
                  AND payload->>'workspaceId' = ?
                  AND payload->>'processorVersion' = ?
                  AND payload->>'resultSha256' = ?
                  AND (payload->>'resultSizeBytes')::bigint = ?
                  AND NOT jsonb_exists(payload, 'leaseToken')
                  AND NOT jsonb_exists(payload, 'resultKey')
                """, Long.class, claim.jobId(), claim.jobId(),
                claim.jobId().toString(), claim.documentId().toString(),
                claim.versionId().toString(), claim.workspaceId().toString(),
                claim.processorVersion(), result.sha256(), result.sizeBytes())).isEqualTo(1L);
    }

    @Test
    void staleAndExpiredCompletionCreateNoEvent() {
        var claim = newClaim();
        assertThat(repository.complete(claim.jobId(), UUID.randomUUID(),
                descriptorFor(claim))).isFalse();
        expire(claim);
        assertThat(repository.complete(claim.jobId(), claim.leaseToken(),
                descriptorFor(claim))).isFalse();
        assertState(claim.jobId(), "RUNNING");
        assertOutcome(claim, "RUNNING");
        assertThat(outboxCount(claim.jobId())).isZero();
    }

    @Test
    void outboxInsertFailureRollsBackResultAndAttemptCompletion() {
        var claim = newClaim();
        // Deliberate conflict: force failure after the result and attempt updates.
        UUID conflictingEvent = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO docgrid.outbox_event
                    (event_id, aggregate_id, aggregate_version, type,
                     schema_version, producer, correlation_id, payload)
                VALUES (?, ?, 1, 'JobCompleted', 1, 'docgrid-job', ?, '{}'::jsonb)
                """, conflictingEvent, claim.jobId(), claim.jobId());
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                repository.complete(claim.jobId(), claim.leaseToken(), descriptorFor(claim)))
                .isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
        assertState(claim.jobId(), "RUNNING");
        assertOutcome(claim, "RUNNING");
        assertThat(jdbc.queryForObject("""
                SELECT result_key IS NULL AND result_sha256 IS NULL
                    AND result_size_bytes IS NULL AND lease_token = ?
                FROM docgrid.processing_job WHERE id = ?
                """, Boolean.class, claim.leaseToken(), claim.jobId())).isTrue();
        assertThat(outboxCount(claim.jobId())).isEqualTo(1L);
        assertThat(jdbc.queryForObject("""
                SELECT event_id FROM docgrid.outbox_event WHERE aggregate_id = ?
                """, UUID.class, claim.jobId())).isEqualTo(conflictingEvent);
    }

    private long outboxCount(UUID jobId) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM docgrid.outbox_event WHERE aggregate_id = ?
                """, Long.class, jobId);
    }


    @Test
    void rejectsDescriptorForAnotherAttemptWithoutChangingState() {
        var claim = newClaim();
        for (String foreignKey : java.util.List.of(
                PublishedResult.keyFor(UUID.randomUUID(), claim.leaseToken()),
                PublishedResult.keyFor(claim.jobId(), UUID.randomUUID()))) {
            var foreign = new PublishedResult(foreignKey, 100, "a".repeat(64));
            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    repository.complete(claim.jobId(), claim.leaseToken(), foreign))
                    .isInstanceOfAny(IllegalArgumentException.class,
                            org.springframework.dao.InvalidDataAccessApiUsageException.class)
                    .hasMessageContaining("Published result does not belong to this attempt");
        }

        assertState(claim.jobId(), "RUNNING");
        assertOutcome(claim, "RUNNING");
        assertThat(jdbc.queryForObject("""
                SELECT result_key IS NULL
                    AND result_sha256 IS NULL
                    AND result_size_bytes IS NULL
                    AND lease_token = ?
                FROM docgrid.processing_job WHERE id = ?
                """, Boolean.class, claim.leaseToken(), claim.jobId())).isTrue();

        assertThat(repository.complete(
                claim.jobId(), claim.leaseToken(), descriptorFor(claim))).isTrue();
        assertOutcome(claim, "SUCCEEDED");
    }

    @Test
    void rejectsIncorrectCompletionToken() {

        var claim = newClaim();

        assertThat(repository.complete(
                claim.jobId(),
                UUID.randomUUID(),
                descriptorFor(claim))).isFalse();

        assertState(claim.jobId(), "RUNNING");
        assertOutcome(claim, "RUNNING");
    }

    @Test
    void rejectsExpiredCompletionToken() {

        var claim = newClaim();
        expire(claim);

        assertThat(repository.complete(
                claim.jobId(),
                claim.leaseToken(),
                descriptorFor(claim))).isFalse();

        assertState(claim.jobId(), "RUNNING");
        assertOutcome(claim, "RUNNING");
    }

    @Test
    void schedulesRetryableFailure() {

        var claim = newClaim();

        assertThat(repository.fail(
                claim.jobId(),
                claim.leaseToken(),
                "TEMPORARY_IO",
                true)).isTrue();

        assertState(claim.jobId(), "RETRY_WAIT");
        assertOutcome(claim, "RETRY");
        assertLeaseCleared(claim.jobId());

        assertThat(jdbc.queryForObject("""
                SELECT next_run_at > updated_at
                FROM docgrid.processing_job
                WHERE id = ?
                """, Boolean.class, claim.jobId()))
                .isTrue();
    }

    @Test
    void permanentFailureDoesNotRetry() {

        var claim = newClaim();

        assertThat(repository.fail(
                claim.jobId(),
                claim.leaseToken(),
                "INVALID_PDF",
                false)).isTrue();

        assertState(claim.jobId(), "FAILED");
        assertOutcome(claim, "FAILED");
        assertLeaseCleared(claim.jobId());

        assertThat(repository.claimNext("another-worker"))
                .isEmpty();
    }

    @Test
    void retryBudgetEndsInFailure() {

        var claim = newClaim();

        for (int attempt = 1; attempt <= 3; attempt++) {

            assertThat(claim.attemptNumber())
                    .isEqualTo(attempt);

            assertThat(repository.fail(
                    claim.jobId(),
                    claim.leaseToken(),
                    "TEMPORARY_IO",
                    true)).isTrue();

            if (attempt < 3) {

                assertState(claim.jobId(), "RETRY_WAIT");
                assertOutcome(claim, "RETRY");

                makeEligible(claim.jobId());

                claim = repository.claimNext("retry-worker")
                        .orElseThrow();
            }
        }

        assertState(claim.jobId(), "FAILED");
        assertOutcome(claim, "FAILED");

        assertThat(jdbc.queryForObject("""
                SELECT count(*)
                FROM docgrid.job_attempt
                WHERE job_id = ?
                """, Long.class, claim.jobId()))
                .isEqualTo(3L);
    }

    @Test
    void cancelsQueuedJob() {

        UUID job = createJob();

        UUID workspace = jdbc.queryForObject("""
                SELECT workspace_id
                FROM docgrid.processing_job
                WHERE id = ?
                """, UUID.class, job);

        UUID owner = jdbc.queryForObject("""
                SELECT owner_id
                FROM docgrid.processing_job
                WHERE id = ?
                """, UUID.class, job);

        assertThat(repository.cancel(job, workspace, owner)
                .name()).isEqualTo("CANCELLED");

        assertState(job, "CANCELLED");

        assertThat(repository.claimNext("worker"))
                .isEmpty();

        assertThat(repository.cancel(job, workspace, owner)
                .name()).isEqualTo("CANCELLED");
    }

    @Test
    void runningCancellationPreventsCompletion() {

        var claim = newClaim();

        assertThat(cancelClaim(claim))
                .isEqualTo("REQUESTED");

        assertState(claim.jobId(), "CANCEL_REQUESTED");

        assertThat(repository.complete(
                claim.jobId(),
                claim.leaseToken(),
                descriptorFor(claim))).isFalse();

        assertThat(repository.heartbeat(
                claim.jobId(),
                claim.leaseToken())).isFalse();

        assertThat(cancelClaim(claim))
                .isEqualTo("REQUESTED");
    }

    @Test
    void acknowledgesCancellation() {

        var claim = newClaim();
        cancelClaim(claim);

        assertThat(repository.acknowledgeCancellation(
                claim.jobId(),
                UUID.randomUUID())).isFalse();

        assertThat(repository.acknowledgeCancellation(
                claim.jobId(),
                claim.leaseToken())).isTrue();

        assertState(claim.jobId(), "CANCELLED");
        assertOutcome(claim, "CANCELLED");
        assertLeaseCleared(claim.jobId());
    }

    @Test
    void rejectsUnauthorizedCancellation() {

        var claim = newClaim();

        assertThat(repository.cancel(
                claim.jobId(),
                claim.workspaceId(),
                UUID.randomUUID()).name())
                .isEqualTo("NOT_FOUND");

        assertThat(repository.cancel(
                claim.jobId(),
                UUID.randomUUID(),
                claim.ownerId()).name())
                .isEqualTo("NOT_FOUND");

        assertState(claim.jobId(), "RUNNING");
    }

    @Test
    void recoversExpiredRunningAttempt() {

        var claim = newClaim();

        assertThat(repository.recoverExpired()).isFalse();

        expire(claim);

        assertThat(repository.recoverExpired()).isTrue();

        assertState(claim.jobId(), "RETRY_WAIT");
        assertOutcome(claim, "EXPIRED");
        assertLeaseCleared(claim.jobId());

        assertThat(repository.recoverExpired()).isFalse();
    }

    @Test
    void recoversExpiredCancellation() {

        var claim = newClaim();

        cancelClaim(claim);
        expire(claim);

        assertThat(repository.recoverExpired()).isTrue();

        assertState(claim.jobId(), "CANCELLED");
        assertOutcome(claim, "CANCELLED");
        assertLeaseCleared(claim.jobId());
    }

    @Test
    void rejectsStaleWorkerAfterReassignment() {

        var first = newClaim();

        expire(first);

        assertThat(repository.recoverExpired()).isTrue();

        makeEligible(first.jobId());

        var second = repository.claimNext("replacement-worker")
                .orElseThrow();

        assertThat(second.jobId())
                .isEqualTo(first.jobId());

        assertThat(second.attemptNumber()).isEqualTo(2);

        assertThat(second.leaseToken())
                .isNotEqualTo(first.leaseToken());

        assertThat(repository.heartbeat(
                first.jobId(),
                first.leaseToken())).isFalse();

        assertThat(repository.complete(
                first.jobId(),
                first.leaseToken(),
                descriptorFor(first))).isFalse();

        assertThat(repository.fail(
                first.jobId(),
                first.leaseToken(),
                "STALE_FAILURE",
                true)).isFalse();

        assertThat(repository.complete(
                second.jobId(),
                second.leaseToken(),
                descriptorFor(second))).isTrue();

        assertOutcome(first, "EXPIRED");
        assertOutcome(second, "SUCCEEDED");
        assertState(second.jobId(), "SUCCEEDED");

        assertThat(jdbc.queryForObject("""
                SELECT result_key
                FROM docgrid.processing_job
                WHERE id = ?
                """, String.class, second.jobId()))
                .isEqualTo(resultKey(second));
    }

    @Test
    @Timeout(20)
    void cancellationAndCompletionHaveOneWinner()
            throws Exception {

        var claim = newClaim();
        var barrier = new CyclicBarrier(2);

        try (var executor = Executors.newFixedThreadPool(2)) {

            var completion = executor.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);

                return repository.complete(
                        claim.jobId(),
                        claim.leaseToken(),
                        descriptorFor(claim));
            });

            var cancellation = executor.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return cancelClaim(claim);
            });

            boolean completed =
                    completion.get(10, TimeUnit.SECONDS);

            String cancelled =
                    cancellation.get(10, TimeUnit.SECONDS);

            if (completed) {

                assertThat(cancelled)
                        .isEqualTo("CONFLICT");

                assertState(claim.jobId(), "SUCCEEDED");
                assertOutcome(claim, "SUCCEEDED");

            } else {

                assertThat(cancelled)
                        .isEqualTo("REQUESTED");

                assertState(
                        claim.jobId(), "CANCEL_REQUESTED");

                assertThat(repository.acknowledgeCancellation(
                        claim.jobId(),
                        claim.leaseToken())).isTrue();

                assertState(claim.jobId(), "CANCELLED");
                assertOutcome(claim, "CANCELLED");
            }
        }
    }

    @Test
    void rollsBackCompletionWhenAttemptCannotClose() {

        var claim = newClaim();

        // Inject inconsistent attempt history.
        jdbc.update("""
                UPDATE docgrid.job_attempt
                SET outcome = 'FAILED',
                    ended_at = clock_timestamp()
                WHERE id = ?
                """, claim.leaseToken());

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> repository.complete(
                        claim.jobId(),
                        claim.leaseToken(),
                        descriptorFor(claim)))
                .isInstanceOf(
                        org.springframework.dao
                                .InvalidDataAccessApiUsageException.class)
                .hasRootCauseInstanceOf(IllegalStateException.class)
                .hasMessageContaining(
                        "Active attempt history is inconsistent");

        assertState(claim.jobId(), "RUNNING");

        assertThat(jdbc.queryForObject("""
                SELECT result_key IS NULL
                   AND result_sha256 IS NULL
                   AND result_size_bytes IS NULL
                   AND lease_token = ?
                FROM docgrid.processing_job
                WHERE id = ?
                """, Boolean.class,
                claim.leaseToken(), claim.jobId()))
                .isTrue();
    }

    @Test
    @Timeout(20)
    void heartbeatCannotRenewLeaseAfterLockWait()
            throws Exception {

        var claim = newClaim();

        try (var executor = Executors.newSingleThreadExecutor();
             var connection = dataSource.getConnection()) {

            connection.setAutoCommit(false);

            Future<Boolean> heartbeat;

            try {
                try (var statement = connection.prepareStatement("""
                        UPDATE docgrid.processing_job
                        SET lease_until = clock_timestamp()
                            + interval '1 second'
                        WHERE id = ?
                        """)) {

                    statement.setObject(1, claim.jobId());
                    assertThat(statement.executeUpdate())
                            .isEqualTo(1);
                }

                heartbeat = executor.submit(
                        () -> repository.heartbeat(
                                claim.jobId(),
                                claim.leaseToken()));

                // The lease uses PostgreSQL's clock, which can diverge from JVM elapsed time.
                try (var check = connection.prepareStatement("""
                        SELECT lease_until <= clock_timestamp() AND EXISTS (
                            SELECT 1 FROM pg_locks
                            WHERE NOT granted
                              AND pg_backend_pid() = ANY(pg_blocking_pids(pid))
                        )
                        FROM docgrid.processing_job WHERE id = ?
                        """)) {
                    check.setObject(1, claim.jobId());
                    // Stay below the heartbeat's three-second lock timeout.
                    long start = System.nanoTime();
                    while (true) {
                        try (var rows = check.executeQuery()) {
                            assertThat(rows.next()).isTrue();
                            if (rows.getBoolean(1)) {
                                break;
                            }
                        }
                        if (System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(2750)) {
                            throw new AssertionError(
                                    "Expected a blocked heartbeat and an expired lease before commit");
                        }
                        Thread.sleep(20);
                    }
                }

                connection.commit();

            } finally {
                connection.rollback();
            }

            assertThat(heartbeat.get(
                    5, TimeUnit.SECONDS)).isFalse();
        }

        assertState(claim.jobId(), "RUNNING");

        assertThat(repository.recoverExpired()).isTrue();

        assertState(claim.jobId(), "RETRY_WAIT");
    }

    @Test
    void rejectsStalePermanentIntegrityFailureAfterReassignment() {
        var first = newClaim();
        expire(first);
        assertThat(repository.recoverExpired()).isTrue();
        assertState(first.jobId(), "RETRY_WAIT");
        assertOutcome(first, "EXPIRED");
        makeEligible(first.jobId());
        var second = repository.claimNext("integrity-replacement-worker").orElseThrow();
        assertThat(second.jobId()).isEqualTo(first.jobId());
        assertThat(second.attemptNumber()).isEqualTo(2);
        assertThat(second.leaseToken()).isNotEqualTo(first.leaseToken());
        var before = jdbc.queryForMap("SELECT * FROM docgrid.processing_job WHERE id = ?", first.jobId());
        assertThat(repository.fail(first.jobId(), first.leaseToken(),
                Code.CONTENT_INTEGRITY_FAILURE.name(), false)).isFalse();
        assertThat(jdbc.queryForMap("SELECT * FROM docgrid.processing_job WHERE id = ?", first.jobId()))
                .isEqualTo(before);
        assertState(second.jobId(), "RUNNING");
        assertOutcome(first, "EXPIRED");
        assertOutcome(second, "RUNNING");
        assertThat(repository.fail(second.jobId(), second.leaseToken(),
                Code.CONTENT_INTEGRITY_FAILURE.name(), false)).isTrue();
        assertState(second.jobId(), "FAILED");
        assertOutcome(first, "EXPIRED");
        assertOutcome(second, "FAILED");
        assertLeaseCleared(second.jobId());
        assertThat(jdbc.queryForObject("""
                SELECT error_code FROM docgrid.processing_job WHERE id = ?
                """, String.class, second.jobId())).isEqualTo(Code.CONTENT_INTEGRITY_FAILURE.name());
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM docgrid.job_attempt WHERE job_id = ?
                """, Long.class, second.jobId())).isEqualTo(2L);
        assertThat(repository.claimNext("unexpected-retry")).isEmpty();
    }

    private JobClaim newClaim() {

        UUID job = createJob();

        var claim = repository.claimNext("lifecycle-worker")
                .orElseThrow();

        assertThat(claim.jobId()).isEqualTo(job);

        return claim;
    }

    private String resultKey(JobClaim claim) {
        return PublishedResult.keyFor(claim.jobId(), claim.leaseToken());
    }

    private PublishedResult descriptorFor(JobClaim claim) {
        return new PublishedResult(resultKey(claim), 100, "a".repeat(64));
    }

    private String cancelClaim(JobClaim claim) {
        return repository.cancel(
                claim.jobId(),
                claim.workspaceId(),
                claim.ownerId()).name();
    }

    private void expire(JobClaim claim) {
        jdbc.update("""
                UPDATE docgrid.processing_job
                SET lease_until = clock_timestamp()
                    - interval '1 second'
                WHERE id = ?
                """, claim.jobId());
    }

    private void makeEligible(UUID job) {
        jdbc.update("""
                UPDATE docgrid.processing_job
                SET next_run_at = clock_timestamp()
                    - interval '1 second'
                WHERE id = ?
                """, job);
    }

    private void assertState(UUID job, String expected) {
        assertThat(jdbc.queryForObject("""
                SELECT state
                FROM docgrid.processing_job
                WHERE id = ?
                """, String.class, job))
                .isEqualTo(expected);
    }

    private void assertOutcome(
            JobClaim claim, String expected) {

        assertThat(jdbc.queryForObject("""
                SELECT outcome
                FROM docgrid.job_attempt
                WHERE id = ?
                """, String.class, claim.leaseToken()))
                .isEqualTo(expected);

        assertThat(jdbc.queryForObject("""
                SELECT ended_at IS NOT NULL
                FROM docgrid.job_attempt
                WHERE id = ?
                """, Boolean.class, claim.leaseToken()))
                .isEqualTo(!expected.equals("RUNNING"));
    }

    private void assertLeaseCleared(UUID job) {

        assertThat(jdbc.queryForObject("""
                SELECT lease_token IS NULL
                   AND lease_until IS NULL
                FROM docgrid.processing_job
                WHERE id = ?
                """, Boolean.class, job))
                .isTrue();
    }

    @Test
    void expiredFinalAttemptBecomesFailed() {

        var claim = newClaim();

        for (int attempt = 1; attempt <= 3; attempt++) {

            assertThat(claim.attemptNumber())
                    .isEqualTo(attempt);

            expire(claim);

            assertThat(repository.recoverExpired())
                    .isTrue();

            assertOutcome(claim, "EXPIRED");
            assertLeaseCleared(claim.jobId());

            if (attempt < 3) {

                assertState(claim.jobId(), "RETRY_WAIT");

                makeEligible(claim.jobId());

                claim = repository.claimNext("recovery-worker")
                        .orElseThrow();
            }
        }

        assertState(claim.jobId(), "FAILED");

        assertThat(repository.claimNext("extra-worker"))
                .isEmpty();

        assertThat(repository.recoverExpired())
                .isFalse();

        assertThat(jdbc.queryForObject("""
                SELECT count(*)
                FROM docgrid.job_attempt
                WHERE job_id = ?
                """, Long.class, claim.jobId()))
                .isEqualTo(3L);
    }

    @Test
    void cancelsJobWaitingForRetry() {

        var claim = newClaim();

        assertThat(repository.fail(
                claim.jobId(),
                claim.leaseToken(),
                "TEMPORARY_IO",
                true)).isTrue();

        assertState(claim.jobId(), "RETRY_WAIT");

        assertThat(cancelClaim(claim))
                .isEqualTo("CANCELLED");

        assertState(claim.jobId(), "CANCELLED");
        assertOutcome(claim, "RETRY");
        assertLeaseCleared(claim.jobId());

        makeEligible(claim.jobId());

        assertThat(repository.claimNext("retry-worker"))
                .isEmpty();
    }

    @Test
    void completedJobCannotBeCancelled() {

        var claim = newClaim();
        String key = resultKey(claim);

        assertThat(repository.complete(
                claim.jobId(),
                claim.leaseToken(),
                descriptorFor(claim))).isTrue();

        assertThat(cancelClaim(claim))
                .isEqualTo("CONFLICT");

        assertState(claim.jobId(), "SUCCEEDED");
        assertOutcome(claim, "SUCCEEDED");
        assertLeaseCleared(claim.jobId());

        assertThat(jdbc.queryForObject("""
                SELECT result_key
                FROM docgrid.processing_job
                WHERE id = ?
                """, String.class, claim.jobId()))
                .isEqualTo(key);
    }

    @Test
    @Timeout(20)
    void concurrentRecoveryClosesAttemptOnce()
            throws Exception {

        var claim = newClaim();

        expire(claim);

        var barrier = new CyclicBarrier(2);

        try (var executor = Executors.newFixedThreadPool(2)) {

            var first = executor.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return repository.recoverExpired();
            });

            var second = executor.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return repository.recoverExpired();
            });

            assertThat(java.util.List.of(
                    first.get(10, TimeUnit.SECONDS),
                    second.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }

        assertState(claim.jobId(), "RETRY_WAIT");
        assertOutcome(claim, "EXPIRED");
        assertLeaseCleared(claim.jobId());

        assertThat(jdbc.queryForObject("""
                SELECT attempt_count
                FROM docgrid.processing_job
                WHERE id = ?
                """, Integer.class, claim.jobId()))
                .isEqualTo(1);

        assertThat(jdbc.queryForObject("""
                SELECT count(*)
                FROM docgrid.job_attempt
                WHERE job_id = ?
                """, Long.class, claim.jobId()))
                .isEqualTo(1L);
    }

    @Autowired
    com.codeforgelabs.docgrid.document.application.DocumentExtractionService
            extractionService;

    @Test
    void extractsClaimedVersionInsteadOfLatest()
            throws Exception {

        var fixture = createVersionFixture();

        UUID job = UUID.randomUUID();

        jdbc.update("""
                INSERT INTO docgrid.processing_job
                    (id, document_id, version_id,
                     workspace_id, owner_id,
                     type, processor_version)
                VALUES (?, ?, ?, ?, ?,
                        'EXTRACT_TEXT', 'native-pdf-v1')
                """,
                job,
                fixture.document(),
                fixture.first(),
                fixture.workspace(),
                fixture.owner());

        var second = insertPdfVersion(
                fixture.document(),
                2,
                "SECOND VERSION CONTENT");

        var claim = repository.claimNext("version-worker")
                .orElseThrow();

        assertThat(claim.jobId()).isEqualTo(job);
        assertThat(claim.versionId()).isEqualTo(fixture.first());

        var result = extractionService.extractVersion(
                claim.documentId(),
                claim.versionId(),
                claim.workspaceId(),
                claim.ownerId());

        assertThat(result.outcome().name())
                .isEqualTo("EXTRACTED");

        assertThat(result.text())
                .contains("FIRST VERSION CONTENT")
                .doesNotContain("SECOND VERSION CONTENT");

        var latest = extractionService.extractVersion(
                fixture.document(),
                second,
                fixture.workspace(),
                fixture.owner());

        assertThat(latest.text())
                .contains("SECOND VERSION CONTENT")
                .doesNotContain("FIRST VERSION CONTENT");
    }

    @Test
    void rejectsVersionWithIncorrectOwner()
            throws Exception {

        var fixture = createVersionFixture();

        expectVersionFailure(() ->
                extractionService.extractVersion(
                        fixture.document(),
                        fixture.first(),
                        fixture.workspace(),
                        UUID.randomUUID()),
                Code.VERSION_NOT_FOUND);
    }

    @Test
    void rejectsVersionWithIncorrectWorkspace()
            throws Exception {

        var fixture = createVersionFixture();

        expectVersionFailure(() ->
                extractionService.extractVersion(
                        fixture.document(),
                        fixture.first(),
                        UUID.randomUUID(),
                        fixture.owner()),
                Code.VERSION_NOT_FOUND);
    }

    @Test
    void rejectsVersionFromAnotherDocument()
            throws Exception {

        var fixture = createVersionFixture();

        UUID anotherDocument = UUID.randomUUID();

        jdbc.update("""
                INSERT INTO docgrid.document
                    (id, workspace_id, owner_id,
                     title, created_at)
                VALUES (?, ?, ?, 'Another document', now())
                """,
                anotherDocument,
                fixture.workspace(),
                fixture.owner());

        UUID anotherVersion = insertPdfVersion(
                anotherDocument,
                1,
                "UNRELATED CONTENT");

        expectVersionFailure(() ->
                extractionService.extractVersion(
                        fixture.document(),
                        anotherVersion,
                        fixture.workspace(),
                        fixture.owner()),
                Code.VERSION_NOT_FOUND);
    }

    @Test
    void rejectsNonexistentVersion()
            throws Exception {

        var fixture = createVersionFixture();

        expectVersionFailure(() ->
                extractionService.extractVersion(
                        fixture.document(),
                        UUID.randomUUID(),
                        fixture.workspace(),
                        fixture.owner()),
                Code.VERSION_NOT_FOUND);
    }

    @Test
    void reportsMissingVersionOriginal()
            throws Exception {

        var fixture = createVersionFixture();

        UUID object = jdbc.queryForObject("""
                SELECT object_id
                FROM docgrid.document_version
                WHERE id = ?
                """, UUID.class, fixture.first());

        java.nio.file.Files.delete(
                temp.resolve("uploads")
                    .resolve(object.toString())
                    .resolve("original.pdf"));

        expectVersionFailure(() ->
                extractionService.extractVersion(
                        fixture.document(),
                        fixture.first(),
                        fixture.workspace(),
                        fixture.owner()),
                Code.STORAGE_UNAVAILABLE);
    }

    @Test
    @Timeout(30)
    void concurrentVersionExtractionsKeepOutputsIsolated()
            throws Exception {

        var fixture = createVersionFixture();

        UUID second = insertPdfVersion(
                fixture.document(),
                2,
                "SECOND VERSION CONTENT");

        var barrier = new CyclicBarrier(2);

        try (var executor = Executors.newFixedThreadPool(2)) {

            var first = executor.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);

                return extractionService.extractVersion(
                        fixture.document(),
                        fixture.first(),
                        fixture.workspace(),
                        fixture.owner());
            });

            var other = executor.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);

                return extractionService.extractVersion(
                        fixture.document(),
                        second,
                        fixture.workspace(),
                        fixture.owner());
            });

            assertThat(first.get(15, TimeUnit.SECONDS).text())
                    .contains("FIRST VERSION CONTENT")
                    .doesNotContain("SECOND VERSION CONTENT");

            assertThat(other.get(15, TimeUnit.SECONDS).text())
                    .contains("SECOND VERSION CONTENT")
                    .doesNotContain("FIRST VERSION CONTENT");
        }
    }

    private VersionFixture createVersionFixture()
            throws Exception {

        UUID document = UUID.randomUUID();
        UUID workspace = UUID.randomUUID();
        UUID owner = UUID.randomUUID();

        jdbc.update("""
                INSERT INTO docgrid.document
                    (id, workspace_id, owner_id,
                     title, created_at)
                VALUES (?, ?, ?, 'Version fixture', now())
                """, document, workspace, owner);

        UUID first = insertPdfVersion(
                document, 1, "FIRST VERSION CONTENT");

        return new VersionFixture(
                document, workspace, owner, first);
    }

    private UUID insertPdfVersion(
            UUID documentId,
            int versionNumber,
            String text) throws Exception {

        UUID object = UUID.randomUUID();
        UUID version = UUID.randomUUID();

        byte[] bytes;

        try (var pdf =
                     new org.apache.pdfbox.pdmodel.PDDocument();
             var output =
                     new java.io.ByteArrayOutputStream()) {

            var page =
                    new org.apache.pdfbox.pdmodel.PDPage();

            pdf.addPage(page);

            try (var content =
                         new org.apache.pdfbox.pdmodel.PDPageContentStream(
                                 pdf, page)) {

                var font =
                        new org.apache.pdfbox.pdmodel.font.PDType1Font(
                                org.apache.pdfbox.pdmodel.font.Standard14Fonts
                                        .FontName.HELVETICA);

                content.beginText();
                content.setFont(font, 12);
                content.newLineAtOffset(50, 700);
                content.showText(text);
                content.endText();
            }

            pdf.save(output);
            bytes = output.toByteArray();
        }

        var directory = temp.resolve("uploads")
                .resolve(object.toString());

        java.nio.file.Files.createDirectories(directory);

        java.nio.file.Files.write(
                directory.resolve("original.pdf"),
                bytes,
                java.nio.file.StandardOpenOption.CREATE_NEW);

        byte[] digest = java.security.MessageDigest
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
                version,
                documentId,
                versionNumber,
                object);

        return version;
    }

    private static void expectVersionFailure(
            Runnable action, Code expected) {

        org.assertj.core.api.Assertions
                .assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(
                        ProcessingFailure.class,
                        failure -> assertThat(
                                failure.code())
                                .isEqualTo(expected));
    }

    private record VersionFixture(
            UUID document,
            UUID workspace,
            UUID owner,
            UUID first) {}

    // Simulate a wall-clock regression without modifying
    // the operating system or PostgreSQL server clock.
    private void futureJobTimestamp(UUID job) {

        jdbc.update("""
                WITH future AS (
                    SELECT clock_timestamp()
                        + interval '1 day' AS stamp
                )
                UPDATE docgrid.processing_job
                SET created_at = future.stamp,
                    updated_at = future.stamp
                FROM future
                WHERE id = ?
                """, job);
    }

    private void assertJobTimestampPreserved(UUID job) {

        assertThat(jdbc.queryForObject("""
                SELECT updated_at = created_at
                FROM docgrid.processing_job
                WHERE id = ?
                """, Boolean.class, job)).isTrue();
    }

    @Test
    void claimPreservesTimestampAfterClockRegression() {

        UUID job = createJob();

        futureJobTimestamp(job);

        var claim = repository.claimNext("clock-regression-worker")
                .orElseThrow();

        assertThat(claim.jobId()).isEqualTo(job);

        assertJobTimestampPreserved(job);

        assertThat(jdbc.queryForObject("""
                SELECT a.started_at >= j.created_at
                FROM docgrid.job_attempt a
                JOIN docgrid.processing_job j ON j.id = a.job_id
                WHERE a.id = ?
                """, Boolean.class, claim.leaseToken())).isTrue();
    }

    @Test
    void heartbeatPreservesTimestampAfterClockRegression() {

        var claim = newClaim();

        futureJobTimestamp(claim.jobId());

        assertThat(repository.heartbeat(
                claim.jobId(), claim.leaseToken())).isTrue();

        assertJobTimestampPreserved(claim.jobId());

        assertState(claim.jobId(), "RUNNING");
    }

    @Test
    void completionPreservesTimestampAfterClockRegression() {

        var claim = newClaim();

        futureJobTimestamp(claim.jobId());

        assertThat(repository.complete(
                claim.jobId(),
                claim.leaseToken(),
                descriptorFor(claim))).isTrue();

        assertJobTimestampPreserved(claim.jobId());

        assertState(claim.jobId(), "SUCCEEDED");
        assertOutcome(claim, "SUCCEEDED");
        assertLeaseCleared(claim.jobId());
    }

    @Test
    void attemptClosurePreservesTimestampAfterClockRegression() {

        var claim = newClaim();

        jdbc.update("""
                UPDATE docgrid.job_attempt
                SET started_at = clock_timestamp()
                    + interval '1 day'
                WHERE id = ?
                """, claim.leaseToken());

        assertThat(repository.complete(
                claim.jobId(),
                claim.leaseToken(),
                descriptorFor(claim))).isTrue();

        assertThat(jdbc.queryForObject("""
                SELECT ended_at = started_at
                FROM docgrid.job_attempt
                WHERE id = ?
                """, Boolean.class, claim.leaseToken())).isTrue();

        assertOutcome(claim, "SUCCEEDED");
        assertLeaseCleared(claim.jobId());
    }

    @Test
    void retryPreservesTimestampAfterClockRegression() {

        var claim = newClaim();

        futureJobTimestamp(claim.jobId());

        assertThat(repository.fail(
                claim.jobId(),
                claim.leaseToken(),
                "TEMPORARY_IO",
                true)).isTrue();

        assertJobTimestampPreserved(claim.jobId());

        assertState(claim.jobId(), "RETRY_WAIT");
        assertOutcome(claim, "RETRY");
        assertLeaseCleared(claim.jobId());
    }

    @Test
    void queuedCancellationPreservesTimestampAfterClockRegression() {

        UUID job = createJob();

        futureJobTimestamp(job);

        UUID workspace = jdbc.queryForObject("""
                SELECT workspace_id
                FROM docgrid.processing_job
                WHERE id = ?
                """, UUID.class, job);

        UUID owner = jdbc.queryForObject("""
                SELECT owner_id
                FROM docgrid.processing_job
                WHERE id = ?
                """, UUID.class, job);

        assertThat(repository.cancel(job, workspace, owner).name())
                .isEqualTo("CANCELLED");

        assertJobTimestampPreserved(job);
        assertState(job, "CANCELLED");
    }

    @Test
    void runningCancellationPreservesTimestampAfterClockRegression() {

        var claim = newClaim();

        futureJobTimestamp(claim.jobId());

        assertThat(cancelClaim(claim)).isEqualTo("REQUESTED");

        assertJobTimestampPreserved(claim.jobId());

        assertState(claim.jobId(), "CANCEL_REQUESTED");
    }

    @Test
    void cancellationAcknowledgementAfterClockRegression() {

        var claim = newClaim();

        assertThat(cancelClaim(claim)).isEqualTo("REQUESTED");

        futureJobTimestamp(claim.jobId());

        assertThat(repository.acknowledgeCancellation(
                claim.jobId(),
                claim.leaseToken())).isTrue();

        assertJobTimestampPreserved(claim.jobId());

        assertState(claim.jobId(), "CANCELLED");
        assertOutcome(claim, "CANCELLED");
        assertLeaseCleared(claim.jobId());
    }

    @Test
    void recoveryPreservesTimestampAfterClockRegression() {

        var claim = newClaim();

        futureJobTimestamp(claim.jobId());

        expire(claim);

        assertThat(repository.recoverExpired()).isTrue();

        assertJobTimestampPreserved(claim.jobId());

        assertState(claim.jobId(), "RETRY_WAIT");
        assertOutcome(claim, "EXPIRED");
        assertLeaseCleared(claim.jobId());
    }

    private UUID createJob() {

        UUID workspace = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        UUID document = UUID.randomUUID();
        UUID version = UUID.randomUUID();
        UUID object = UUID.randomUUID();
        UUID job = UUID.randomUUID();

        jdbc.update("""
                INSERT INTO docgrid.stored_object
                    (id, storage_key, sha256,
                     size_bytes, created_at)
                VALUES (?, ?, ?, 1, now())
                """,
                object,
                object.toString(),
                new byte[32]);

        jdbc.update("""
                INSERT INTO docgrid.document
                    (id, workspace_id, owner_id,
                     title, created_at)
                VALUES (?, ?, ?, 'Lifecycle fixture', now())
                """, document, workspace, owner);

        jdbc.update("""
                INSERT INTO docgrid.document_version
                    (id, document_id, version_no,
                     object_id, media_type,
                     duplicate_detected_at_upload)
                VALUES (?, ?, 1, ?, 'application/pdf', false)
                """, version, document, object);

        jdbc.update("""
                INSERT INTO docgrid.processing_job
                    (id, document_id, version_id,
                     workspace_id, owner_id,
                     type, processor_version)
                VALUES (?, ?, ?, ?, ?,
                        'EXTRACT_TEXT', 'native-pdf-v1')
                """, job, document, version,
                workspace, owner);

        return job;
    }
}
