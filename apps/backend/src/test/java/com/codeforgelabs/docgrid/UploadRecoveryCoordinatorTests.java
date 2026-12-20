package com.codeforgelabs.docgrid;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import java.io.IOException;
import java.time.Instant;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import com.codeforgelabs.docgrid.storage.LocalUploadStorage;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.codeforgelabs.docgrid.document.application.UploadRecoveryCoordinator;
import com.codeforgelabs.docgrid.document.persistence.UploadAttemptRepository;

@ActiveProfiles("dev")
@Import(PostgreSqlMigrationTests.ContainerConfiguration.class)
@SpringBootTest(properties = {
        "DOCGRID_DB_RUNTIME_PASSWORD=test",
        "DOCGRID_DB_MIGRATION_PASSWORD=test",
        "DOCGRID_DEV_PASSWORD=local-upload-fixture"
})
class UploadRecoveryCoordinatorTests {

    @TempDir
    static Path temp;

    @DynamicPropertySource
    static void storageDirectory(DynamicPropertyRegistry properties) {
        properties.add("docgrid.storage.root",
                () -> temp.resolve("recovery-objects").toString());
    }

    @MockitoSpyBean
    LocalUploadStorage storage;

    @AfterEach
    void resetStorageSpy() {
        reset(storage);
    }

    @Autowired
    UploadAttemptRepository attempts;

    @Autowired
    UploadRecoveryCoordinator recovery;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void abandonedOriginalIsDeletedAndAttemptIsReclaimed() throws Exception {
        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        String storageKey = objectId + "/original.pdf";

        attempts.create(attemptId, objectId, storageKey,
                Duration.ofMinutes(5));

        Path original = temp.resolve("recovery-objects")
                .resolve(storageKey);

        Files.createDirectories(original.getParent());
        Files.writeString(original, "unpublished-original",
                StandardCharsets.UTF_8);

        assertThat(Files.isRegularFile(original)).isTrue();
        assertThat(attempts.abandon(attemptId, 1)).isTrue();

        assertThat(recovery.recover(attemptId, objectId, storageKey))
                .isTrue();

        assertThat(Files.exists(original)).isFalse();

        assertThat(jdbc.queryForObject("""
                SELECT state
                FROM docgrid.upload_attempt
                WHERE id = ?
                """, String.class, attemptId))
                .isEqualTo("RECLAIMED");

        assertThat(recovery.recover(attemptId, objectId, storageKey))
                .isFalse();
    }
    @Test
    void persistedMetadataPreventsRecoveryDeletion() throws Exception {
        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        String storageKey = objectId + "/original.pdf";

        attempts.create(attemptId, objectId, storageKey,
                Duration.ofMinutes(5));

        Path original = temp.resolve("recovery-objects")
                .resolve(storageKey);

        Files.createDirectories(original.getParent());
        Files.writeString(original, "committed-original",
                StandardCharsets.UTF_8);

        assertThat(attempts.abandon(attemptId, 1)).isTrue();

        jdbc.update("""
                INSERT INTO docgrid.stored_object
                    (id, storage_key, sha256, size_bytes, created_at)
                VALUES (?, ?, ?, ?, clock_timestamp())
                """,
                objectId,
                storageKey,
                new byte[32],
                Files.size(original));

        assertThat(recovery.recover(attemptId, objectId, storageKey))
                .isFalse();

        assertThat(Files.readString(original))
                .isEqualTo("committed-original");

        assertThat(jdbc.queryForObject("""
                SELECT state
                FROM docgrid.upload_attempt
                WHERE id = ?
                """, String.class, attemptId))
                .isEqualTo("RECOVERY_FAILED");

        var terminal = jdbc.queryForMap("""
                SELECT recovery_failure_reason,
                       claim_token, cleanup_attempts,
                       lease_expires_at, next_recovery_at
                FROM docgrid.upload_attempt
                WHERE id = ?
                """, attemptId);

        assertThat(terminal.get("recovery_failure_reason"))
                .isEqualTo("PERSISTED_METADATA_CONFLICT");

        assertThat(((Number) terminal.get("claim_token"))
                .longValue()).isEqualTo(2L);

        assertThat(((Number) terminal.get("cleanup_attempts"))
                .intValue()).isEqualTo(1);

        assertThat(terminal.get("lease_expires_at")).isNull();
        assertThat(terminal.get("next_recovery_at")).isNull();

        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM docgrid.stored_object
                WHERE id = ? AND storage_key = ?
                """, Long.class, objectId, storageKey))
                .isEqualTo(1L);

        assertThat(recovery.recover(
                attemptId, objectId, storageKey))
                .isFalse();

        assertThat(attempts.findRecoveryCandidates(100))
                .noneMatch(candidate ->
                        candidate.attemptId().equals(attemptId));

        org.mockito.Mockito.verify(
                storage, org.mockito.Mockito.never())
                .deleteOriginalForRecovery(objectId);

        assertThat(Files.readString(original))
                .isEqualTo("committed-original");
    }

    @Test
    void incorrectObjectIdentityCannotDeleteFile() throws Exception {
        UUID attemptId = UUID.randomUUID();
        UUID correctObjectId = UUID.randomUUID();
        UUID wrongObjectId = UUID.randomUUID();

        String correctKey = correctObjectId + "/original.pdf";
        String wrongKey = wrongObjectId + "/original.pdf";

        attempts.create(attemptId, correctObjectId, correctKey,
                Duration.ofMinutes(5));

        Path root = temp.resolve("recovery-objects");
        Path correctFile = root.resolve(correctKey);
        Path wrongFile = root.resolve(wrongKey);

        Files.createDirectories(correctFile.getParent());
        Files.createDirectories(wrongFile.getParent());

        Files.writeString(correctFile, "correct-original");
        Files.writeString(wrongFile, "unrelated-original");

        assertThat(attempts.abandon(attemptId, 1)).isTrue();

        assertThat(recovery.recover(attemptId, wrongObjectId, wrongKey))
                .isFalse();

        assertThat(Files.readString(correctFile))
                .isEqualTo("correct-original");

        assertThat(Files.readString(wrongFile))
                .isEqualTo("unrelated-original");

        assertThat(jdbc.queryForObject("""
                SELECT state
                FROM docgrid.upload_attempt
                WHERE id = ?
                """, String.class, attemptId))
                .isEqualTo("ABANDONED");

        assertThat(jdbc.queryForObject("""
                SELECT claim_token
                FROM docgrid.upload_attempt
                WHERE id = ?
                """, Long.class, attemptId))
                .isEqualTo(1L);

        assertThat(jdbc.queryForObject("""
                SELECT cleanup_attempts
                FROM docgrid.upload_attempt
                WHERE id = ?
                """, Integer.class, attemptId))
                .isZero();
    }
    @Test
    void ioFailureSchedulesDurableRetryWithoutReclaimingOriginal()
            throws Exception {
        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        String storageKey = objectId + "/original.pdf";

        attempts.create(attemptId, objectId, storageKey,
                Duration.ofMinutes(5));

        Path original = temp.resolve("recovery-objects")
                .resolve(storageKey);

        Files.createDirectories(original.getParent());
        Files.writeString(original, "retry-original");

        assertThat(attempts.abandon(attemptId, 1L)).isTrue();

        doThrow(new IOException("injected recovery deletion failure"))
                .when(storage)
                .deleteOriginalForRecovery(objectId);

        java.sql.Timestamp before = jdbc.queryForObject(
                "SELECT clock_timestamp()",
                java.sql.Timestamp.class);

        assertThat(recovery.recover(attemptId, objectId, storageKey))
                .isFalse();

        java.sql.Timestamp after = jdbc.queryForObject(
                "SELECT clock_timestamp()",
                java.sql.Timestamp.class);

        var row = jdbc.queryForMap("""
                SELECT state, claim_token, cleanup_attempts,
                       next_recovery_at
                FROM docgrid.upload_attempt
                WHERE id = ?
                """, attemptId);

        assertThat(row.get("state")).isEqualTo("RECLAIM_PENDING");
        assertThat(((Number) row.get("claim_token")).longValue())
                .isEqualTo(2L);
        assertThat(((Number) row.get("cleanup_attempts")).intValue())
                .isEqualTo(1);

        Instant retryAt = ((java.sql.Timestamp)
                row.get("next_recovery_at")).toInstant();

        assertThat(retryAt)
                .isAfterOrEqualTo(before.toInstant().plusSeconds(60))
                .isBeforeOrEqualTo(after.toInstant().plusSeconds(60));

        assertThat(Files.readString(original))
                .isEqualTo("retry-original");

        assertThat(attempts.findRecoveryCandidates(100))
                .noneMatch(candidate ->
                        candidate.attemptId().equals(attemptId));

        assertThat(attempts.claimForRecovery(
                attemptId, objectId, storageKey, Duration.ofMinutes(5)))
                .isNull();
        // RESULT=DG011_RETRY_TO_SUCCESS_TEST_ADDED
        reset(storage);

        jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET next_recovery_at = clock_timestamp() - interval '1 second'
                WHERE id = ?
                """, attemptId);

        assertThat(recovery.recover(attemptId, objectId, storageKey))
                .isTrue();

        assertThat(Files.exists(original)).isFalse();

        var recovered = jdbc.queryForMap("""
                SELECT state, claim_token, cleanup_attempts,
                       next_recovery_at
                FROM docgrid.upload_attempt
                WHERE id = ?
                """, attemptId);

        assertThat(recovered.get("state")).isEqualTo("RECLAIMED");
        assertThat(recovered.get("next_recovery_at")).isNull();
        assertThat(((Number) recovered.get("claim_token")).longValue())
                .isEqualTo(3L);
        assertThat(((Number) recovered.get("cleanup_attempts")).intValue())
                .isEqualTo(2);

        assertThat(recovery.recover(attemptId, objectId, storageKey))
                .isFalse();
    }


    @Test
    void repeatedIoFailuresTerminalizeAfterFifthClaim()
            throws Exception {

        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        String storageKey = objectId + "/original.pdf";

        attempts.create(
                attemptId, objectId, storageKey,
                Duration.ofMinutes(5));

        Path original = temp.resolve("recovery-objects")
                .resolve(storageKey);

        Files.createDirectories(original.getParent());
        Files.writeString(original, "persistent-failure-original");

        assertThat(attempts.abandon(attemptId, 1L)).isTrue();

        doThrow(new IOException("injected persistent I/O failure"))
                .when(storage)
                .deleteOriginalForRecovery(objectId);

        try {
            for (int claim = 1; claim <= 5; claim++) {

                Instant before = jdbc.queryForObject(
                        "SELECT clock_timestamp()",
                        java.sql.Timestamp.class).toInstant();

                assertThat(recovery.recover(
                        attemptId, objectId, storageKey))
                        .isFalse();

                Instant after = jdbc.queryForObject(
                        "SELECT clock_timestamp()",
                        java.sql.Timestamp.class).toInstant();

                var row = jdbc.queryForMap("""
                        SELECT state, claim_token,
                               cleanup_attempts,
                               next_recovery_at,
                               lease_expires_at,
                               recovery_failure_reason
                        FROM docgrid.upload_attempt
                        WHERE id = ?
                        """, attemptId);

                assertThat(((Number) row.get("claim_token"))
                        .longValue()).isEqualTo(claim + 1L);

                assertThat(((Number) row.get("cleanup_attempts"))
                        .intValue()).isEqualTo(claim);

                assertThat(Files.readString(original))
                        .isEqualTo("persistent-failure-original");

                if (claim == 5) {
                    assertThat(row.get("state"))
                            .isEqualTo("RECOVERY_FAILED");

                    assertThat(row.get("recovery_failure_reason"))
                            .isEqualTo("IO_RETRY_EXHAUSTED");

                    assertThat(row.get("next_recovery_at"))
                            .isNull();

                    assertThat(row.get("lease_expires_at"))
                            .isNull();

                    break;
                }

                assertThat(row.get("state"))
                        .isEqualTo("RECLAIM_PENDING");

                assertThat(row.get("recovery_failure_reason"))
                        .isNull();

                long delaySeconds = 60L * (1L << (claim - 1));

                Instant retryAt = ((java.sql.Timestamp)
                        row.get("next_recovery_at")).toInstant();

                assertThat(retryAt)
                        .isAfterOrEqualTo(
                                before.plusSeconds(delaySeconds))
                        .isBeforeOrEqualTo(
                                after.plusSeconds(delaySeconds));

                assertThat(recovery.recover(
                        attemptId, objectId, storageKey))
                        .isFalse();

                assertThat(attempts.findRecoveryCandidates(100))
                        .noneMatch(candidate ->
                                candidate.attemptId().equals(attemptId));

                jdbc.update("""
                        UPDATE docgrid.upload_attempt
                        SET next_recovery_at =
                            clock_timestamp() - interval '1 second'
                        WHERE id = ?
                        """, attemptId);
            }

            assertThat(recovery.recover(
                    attemptId, objectId, storageKey))
                    .isFalse();

            assertThat(attempts.findRecoveryCandidates(100))
                    .noneMatch(candidate ->
                            candidate.attemptId().equals(attemptId));

            org.mockito.Mockito.verify(
                    storage, org.mockito.Mockito.times(5))
                    .deleteOriginalForRecovery(objectId);

            assertThat(Files.readString(original))
                    .isEqualTo("persistent-failure-original");

        } finally {
            jdbc.update("""
                    DELETE FROM docgrid.upload_attempt
                    WHERE id = ?
                    """, attemptId);

            Files.deleteIfExists(original);
            Files.deleteIfExists(original.getParent());
        }
    }



    @Test
    void recoveryConvergesAfterFailureFollowingFilesystemDeletion()
            throws Exception {

        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        String storageKey = objectId + "/original.pdf";

        attempts.create(
                attemptId, objectId, storageKey,
                Duration.ofMinutes(5));

        Path original = temp.resolve("recovery-objects")
                .resolve(storageKey);

        Files.createDirectories(original.getParent());
        Files.writeString(original, "crash-boundary-original");

        assertThat(attempts.abandon(attemptId, 1L)).isTrue();

        try {
            org.mockito.Mockito.doAnswer(invocation -> {

                assertThat(
                        org.springframework.transaction.support
                                .TransactionSynchronizationManager
                                .isActualTransactionActive())
                        .isTrue();

                invocation.callRealMethod();

                assertThat(Files.notExists(original)).isTrue();
                assertThat(Files.notExists(original.getParent()))
                        .isTrue();

                throw new IllegalStateException(
                        "Injected failure after filesystem deletion");

            }).when(storage).deleteOriginalForRecovery(objectId);

            org.assertj.core.api.Assertions.assertThatThrownBy(
                    () -> recovery.recover(
                            attemptId, objectId, storageKey))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(
                            "Injected failure after filesystem deletion");

            assertThat(Files.notExists(original)).isTrue();

            var interrupted = jdbc.queryForMap("""
                    SELECT state, claim_token, cleanup_attempts,
                           lease_expires_at, next_recovery_at,
                           recovery_failure_reason
                    FROM docgrid.upload_attempt
                    WHERE id = ?
                    """, attemptId);

            assertThat(interrupted.get("state"))
                    .isEqualTo("RECLAIM_PENDING");

            assertThat(((Number) interrupted.get("claim_token"))
                    .longValue()).isEqualTo(2L);

            assertThat(((Number) interrupted.get("cleanup_attempts"))
                    .intValue()).isEqualTo(1);

            assertThat(interrupted.get("lease_expires_at"))
                    .isNotNull();

            assertThat(interrupted.get("next_recovery_at"))
                    .isNull();

            assertThat(interrupted.get("recovery_failure_reason"))
                    .isNull();

            reset(storage);

            assertThat(recovery.recover(
                    attemptId, objectId, storageKey))
                    .isFalse();

            org.mockito.Mockito.verify(
                    storage, org.mockito.Mockito.never())
                    .deleteOriginalForRecovery(objectId);

            assertThat(jdbc.update("""
                    UPDATE docgrid.upload_attempt
                    SET lease_expires_at =
                        clock_timestamp() - interval '1 second'
                    WHERE id = ?
                      AND state = 'RECLAIM_PENDING'
                      AND claim_token = 2
                    """, attemptId)).isEqualTo(1);

            assertThat(attempts.findRecoveryCandidates(100))
                    .anyMatch(candidate ->
                            candidate.attemptId().equals(attemptId));

            assertThat(recovery.recover(
                    attemptId, objectId, storageKey))
                    .isTrue();

            assertThat(Files.notExists(original)).isTrue();

            var recovered = jdbc.queryForMap("""
                    SELECT state, claim_token, cleanup_attempts,
                           lease_expires_at, next_recovery_at,
                           recovery_failure_reason
                    FROM docgrid.upload_attempt
                    WHERE id = ?
                    """, attemptId);

            assertThat(recovered.get("state"))
                    .isEqualTo("RECLAIMED");

            assertThat(((Number) recovered.get("claim_token"))
                    .longValue()).isEqualTo(3L);

            assertThat(((Number) recovered.get("cleanup_attempts"))
                    .intValue()).isEqualTo(2);

            assertThat(recovered.get("lease_expires_at")).isNull();
            assertThat(recovered.get("next_recovery_at")).isNull();
            assertThat(recovered.get("recovery_failure_reason"))
                    .isNull();

            assertThat(recovery.recover(
                    attemptId, objectId, storageKey))
                    .isFalse();

            assertThat(attempts.findRecoveryCandidates(100))
                    .noneMatch(candidate ->
                            candidate.attemptId().equals(attemptId));

            org.mockito.Mockito.verify(
                    storage, org.mockito.Mockito.times(1))
                    .deleteOriginalForRecovery(objectId);

        } finally {
            reset(storage);

            jdbc.update("""
                    DELETE FROM docgrid.upload_attempt
                    WHERE id = ?
                    """, attemptId);

            Files.deleteIfExists(original);
            Files.deleteIfExists(original.getParent());
        }
    }



    @Autowired
    com.codeforgelabs.docgrid.storage.ObjectFileLock recoveryObjectLock;

    @Test
    void staleRecoveryWorkerCannotDeleteAfterClaimReassignment()
            throws Exception {

        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        String storageKey = objectId + "/original.pdf";

        attempts.create(
                attemptId, objectId, storageKey,
                Duration.ofMinutes(5));

        Path original = temp.resolve("recovery-objects")
                .resolve(storageKey);

        Files.createDirectories(original.getParent());
        Files.writeString(original, "concurrent-recovery-original");

        assertThat(attempts.abandon(attemptId, 1L)).isTrue();

        var pool = java.util.concurrent.Executors
                .newFixedThreadPool(2);

        var deletingThread =
                new java.util.concurrent.atomic.AtomicReference<Thread>();

        var workerAThread =
                new java.util.concurrent.atomic.AtomicReference<Thread>();

        var workerBThread =
                new java.util.concurrent.atomic.AtomicReference<Thread>();

        try {
            org.mockito.Mockito.doAnswer(invocation -> {

                deletingThread.set(Thread.currentThread());

                return invocation.callRealMethod();

            }).when(storage).deleteOriginalForRecovery(objectId);

            java.util.concurrent.Future<Boolean> first;
            java.util.concurrent.Future<Boolean> second;

            try (var held = recoveryObjectLock.acquire(objectId)) {

                first = pool.submit(() -> {

                    workerAThread.set(Thread.currentThread());

                    return recovery.recover(
                            attemptId, objectId, storageKey);
                });

                awaitRecoveryToken(attemptId, 2L);

                assertThat(first.isDone()).isFalse();
                assertThat(Files.exists(original)).isTrue();

                assertThat(jdbc.update("""
                        UPDATE docgrid.upload_attempt
                        SET lease_expires_at =
                            clock_timestamp() - interval '1 second'
                        WHERE id = ?
                          AND state = 'RECLAIM_PENDING'
                          AND claim_token = 2
                        """, attemptId)).isEqualTo(1);

                second = pool.submit(() -> {

                    workerBThread.set(Thread.currentThread());

                    return recovery.recover(
                            attemptId, objectId, storageKey);
                });

                awaitRecoveryToken(attemptId, 3L);

                assertThat(first.isDone()).isFalse();
                assertThat(second.isDone()).isFalse();

                assertThat(Files.exists(original)).isTrue();

                org.mockito.Mockito.verify(
                        storage, org.mockito.Mockito.never())
                        .deleteOriginalForRecovery(objectId);
            }

            assertThat(first.get(
                    15, java.util.concurrent.TimeUnit.SECONDS))
                    .isFalse();

            assertThat(second.get(
                    15, java.util.concurrent.TimeUnit.SECONDS))
                    .isTrue();

            assertThat(workerAThread.get()).isNotNull();
            assertThat(workerBThread.get()).isNotNull();

            assertThat(workerAThread.get())
                    .isNotSameAs(workerBThread.get());

            assertThat(deletingThread.get())
                    .isSameAs(workerBThread.get());

            assertThat(Files.notExists(original)).isTrue();

            org.mockito.Mockito.verify(
                    storage, org.mockito.Mockito.times(1))
                    .deleteOriginalForRecovery(objectId);

            var row = jdbc.queryForMap("""
                    SELECT state, claim_token, cleanup_attempts,
                           lease_expires_at, recovery_failure_reason
                    FROM docgrid.upload_attempt
                    WHERE id = ?
                    """, attemptId);

            assertThat(row.get("state")).isEqualTo("RECLAIMED");

            assertThat(((Number) row.get("claim_token"))
                    .longValue()).isEqualTo(3L);

            assertThat(((Number) row.get("cleanup_attempts"))
                    .intValue()).isEqualTo(2);

            assertThat(row.get("lease_expires_at")).isNull();
            assertThat(row.get("recovery_failure_reason")).isNull();

            assertThat(recovery.recover(
                    attemptId, objectId, storageKey)).isFalse();

            assertThat(attempts.findRecoveryCandidates(100))
                    .noneMatch(candidate ->
                            candidate.attemptId().equals(attemptId));

            org.mockito.Mockito.verify(
                    storage, org.mockito.Mockito.times(1))
                    .deleteOriginalForRecovery(objectId);

        } finally {

            pool.shutdownNow();

            if (!pool.awaitTermination(
                    20, java.util.concurrent.TimeUnit.SECONDS)) {

                throw new IllegalStateException(
                        "Recovery test workers did not terminate");
            }

            reset(storage);

            jdbc.update("""
                    DELETE FROM docgrid.upload_attempt
                    WHERE id = ?
                    """, attemptId);

            Files.deleteIfExists(original);
            Files.deleteIfExists(original.getParent());
        }
    }

    private void awaitRecoveryToken(
            UUID attemptId, long expectedToken)
            throws InterruptedException {

        long deadline = System.nanoTime()
                + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);

        Long observed = null;

        while (System.nanoTime() < deadline) {

            observed = jdbc.queryForObject("""
                    SELECT claim_token
                    FROM docgrid.upload_attempt
                    WHERE id = ?
                    """, Long.class, attemptId);

            if (Long.valueOf(expectedToken).equals(observed)) {
                return;
            }

            Thread.sleep(25);
        }

        assertThat(observed)
                .as("Expected committed recovery claim token")
                .isEqualTo(expectedToken);
    }



    @Autowired
    org.springframework.transaction.PlatformTransactionManager
            publicationTransactionManager;

    @Test
    void publicationCommitFencesWaitingRecovery() throws Exception {
        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        String storageKey = objectId + "/original.pdf";

        Path directory = temp.resolve("recovery-objects")
                .resolve(objectId.toString());

        Files.createDirectories(directory);

        Path original = directory.resolve("original.pdf");

        byte[] content = "publication-race-original"
                .getBytes(StandardCharsets.UTF_8);

        Files.write(original, content);

        var pool = java.util.concurrent.Executors
                .newSingleThreadExecutor();

        var transaction =
                new org.springframework.transaction.support
                        .TransactionTemplate(
                                publicationTransactionManager);

        transaction.setIsolationLevel(
                org.springframework.transaction.TransactionDefinition
                        .ISOLATION_READ_COMMITTED);

        transaction.setTimeout(30);

        try {
            attempts.create(
                    attemptId,
                    objectId,
                    storageKey,
                    Duration.ofMinutes(5));

            assertThat(attempts.markReady(attemptId, 1))
                    .isTrue();

            jdbc.update("""
                    UPDATE docgrid.upload_attempt
                    SET lease_expires_at =
                        clock_timestamp() + interval '3 seconds'
                    WHERE id = ?
                    """, attemptId);

            var pendingRecovery = transaction.execute(status -> {
                assertThat(attempts.publish(
                        attemptId, objectId, storageKey, 1))
                        .isTrue();

                Integer publisherPid = jdbc.queryForObject(
                        "SELECT pg_backend_pid()", Integer.class);

                jdbc.update("""
                        INSERT INTO docgrid.stored_object
                            (id, storage_key, sha256,
                             size_bytes, created_at)
                        VALUES (?, ?, ?, ?, clock_timestamp())
                        """,
                        objectId,
                        storageKey,
                        new byte[32],
                        content.length);

                var future = pool.submit(() -> {
                    long deadline = System.nanoTime()
                            + Duration.ofSeconds(10).toNanos();

                    while (!Boolean.TRUE.equals(
                            jdbc.queryForObject("""
                                    SELECT lease_expires_at
                                           <= clock_timestamp()
                                    FROM docgrid.upload_attempt
                                    WHERE id = ?
                                    """,
                                    Boolean.class, attemptId))) {

                        if (System.nanoTime() >= deadline) {
                            throw new IllegalStateException(
                                    "Fixture lease did not expire");
                        }

                        Thread.sleep(25);
                    }

                    return recovery.recover(
                            attemptId, objectId, storageKey);
                });

                long deadline = System.nanoTime()
                        + Duration.ofSeconds(15).toNanos();

                boolean observedLockWait = false;

                while (System.nanoTime() < deadline) {
                    observedLockWait = Boolean.TRUE.equals(
                            jdbc.queryForObject("""
                                    SELECT EXISTS (
                                        SELECT 1
                                        FROM pg_stat_activity a
                                        WHERE ? = ANY(
                                            pg_blocking_pids(a.pid))
                                          AND a.wait_event_type = 'Lock'
                                    )
                                    """,
                                    Boolean.class, publisherPid));

                    if (observedLockWait || future.isDone()) {
                        break;
                    }

                    java.util.concurrent.locks.LockSupport
                            .parkNanos(
                                    Duration.ofMillis(25).toNanos());
                }

                assertThat(observedLockWait)
                        .as("Recovery must wait on publication")
                        .isTrue();

                assertThat(future.isDone()).isFalse();
                assertThat(Files.exists(original)).isTrue();

                return future;
            });

            assertThat(pendingRecovery).isNotNull();

            assertThat(pendingRecovery.get(
                    10, java.util.concurrent.TimeUnit.SECONDS))
                    .isFalse();

            var row = jdbc.queryForMap("""
                    SELECT state, claim_token, cleanup_attempts
                    FROM docgrid.upload_attempt
                    WHERE id = ?
                    """, attemptId);

            assertThat(row.get("state"))
                    .isEqualTo("PUBLISHED");

            assertThat(((Number) row.get("claim_token"))
                    .longValue()).isEqualTo(1L);

            assertThat(((Number) row.get("cleanup_attempts"))
                    .intValue()).isZero();

            assertThat(jdbc.queryForObject("""
                    SELECT count(*)
                    FROM docgrid.stored_object
                    WHERE id = ?
                    """, Long.class, objectId))
                    .isEqualTo(1L);

            assertThat(Files.readAllBytes(original))
                    .containsExactly(content);

            org.mockito.Mockito.verify(
                    storage, org.mockito.Mockito.never())
                    .deleteOriginalForRecovery(objectId);

            assertThat(attempts.findRecoveryCandidates(100))
                    .noneMatch(candidate ->
                            candidate.attemptId().equals(attemptId));

        } finally {
            pool.shutdownNow();

            if (!pool.awaitTermination(
                    20, java.util.concurrent.TimeUnit.SECONDS)) {
                throw new IllegalStateException(
                        "Recovery executor did not terminate");
            }

            jdbc.update("""
                    DELETE FROM docgrid.stored_object
                    WHERE id = ?
                    """, objectId);

            jdbc.update("""
                    DELETE FROM docgrid.upload_attempt
                    WHERE id = ?
                    """, attemptId);

            Files.deleteIfExists(original);
            Files.deleteIfExists(directory);
        }
    }



    @Test
    void recoveryCommitFencesStalePublication() throws Exception {
        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        String storageKey = objectId + "/original.pdf";

        Path directory = temp.resolve("recovery-objects")
                .resolve(objectId.toString());

        Files.createDirectories(directory);

        Path original = directory.resolve("original.pdf");

        Files.writeString(original, "expired-upload-original");

        var transaction =
                new org.springframework.transaction.support
                        .TransactionTemplate(
                                publicationTransactionManager);

        transaction.setIsolationLevel(
                org.springframework.transaction.TransactionDefinition
                        .ISOLATION_READ_COMMITTED);

        try {
            attempts.create(
                    attemptId,
                    objectId,
                    storageKey,
                    Duration.ofMinutes(5));

            assertThat(attempts.markReady(attemptId, 1))
                    .isTrue();

            assertThat(Files.exists(original)).isTrue();

            assertThat(jdbc.update("""
                    UPDATE docgrid.upload_attempt
                    SET lease_expires_at =
                        clock_timestamp() - interval '1 second'
                    WHERE id = ?
                    """, attemptId))
                    .isEqualTo(1);

            assertThat(recovery.recover(
                    attemptId, objectId, storageKey))
                    .isTrue();

            assertThat(Files.notExists(original)).isTrue();

            Boolean published = transaction.execute(status ->
                    attempts.publish(
                            attemptId,
                            objectId,
                            storageKey,
                            1));

            assertThat(published)
                    .as("Stale uploader cannot publish reclaimed object")
                    .isFalse();

            var row = jdbc.queryForMap("""
                    SELECT state, claim_token,
                           cleanup_attempts, published_at,
                           lease_expires_at, next_recovery_at
                    FROM docgrid.upload_attempt
                    WHERE id = ?
                    """, attemptId);

            assertThat(row.get("state"))
                    .isEqualTo("RECLAIMED");

            assertThat(((Number) row.get("claim_token"))
                    .longValue()).isEqualTo(2L);

            assertThat(((Number) row.get("cleanup_attempts"))
                    .intValue()).isEqualTo(1);

            assertThat(row.get("published_at")).isNull();
            assertThat(row.get("lease_expires_at")).isNull();
            assertThat(row.get("next_recovery_at")).isNull();

            assertThat(jdbc.queryForObject("""
                    SELECT count(*)
                    FROM docgrid.stored_object
                    WHERE id = ? OR storage_key = ?
                    """, Long.class, objectId, storageKey))
                    .isZero();

            assertThat(jdbc.queryForObject("""
                    SELECT count(*)
                    FROM docgrid.document_version
                    WHERE object_id = ?
                    """, Long.class, objectId))
                    .isZero();

            assertThat(recovery.recover(
                    attemptId, objectId, storageKey))
                    .isFalse();

            org.mockito.Mockito.verify(
                    storage, org.mockito.Mockito.times(1))
                    .deleteOriginalForRecovery(objectId);

            assertThat(attempts.findRecoveryCandidates(100))
                    .noneMatch(candidate ->
                            candidate.attemptId().equals(attemptId));

        } finally {
            jdbc.update("""
                    DELETE FROM docgrid.upload_attempt
                    WHERE id = ?
                    """, attemptId);

            Files.deleteIfExists(original);
            Files.deleteIfExists(directory);
        }
    }

}