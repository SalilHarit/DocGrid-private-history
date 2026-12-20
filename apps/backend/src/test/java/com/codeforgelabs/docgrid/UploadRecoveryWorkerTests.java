package com.codeforgelabs.docgrid;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import java.io.IOException;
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

import com.codeforgelabs.docgrid.document.application.UploadRecoveryWorker;
import com.codeforgelabs.docgrid.document.persistence.UploadAttemptRepository;

@ActiveProfiles("dev")
@Import(PostgreSqlMigrationTests.ContainerConfiguration.class)
@SpringBootTest(properties = {
        "DOCGRID_DB_RUNTIME_PASSWORD=test",
        "DOCGRID_DB_MIGRATION_PASSWORD=test",
        "DOCGRID_DEV_PASSWORD=local-upload-fixture"
})
class UploadRecoveryWorkerTests {

    @TempDir
    static Path temp;

    @DynamicPropertySource
    static void storageDirectory(DynamicPropertyRegistry properties) {
        properties.add("docgrid.storage.root",
                () -> temp.resolve("worker-objects").toString());
    }

    @Autowired
    UploadAttemptRepository attempts;

    @MockitoSpyBean
    LocalUploadStorage storage;

    @AfterEach
    void resetStorageSpy() {
        reset(storage);
    }

    @Autowired
    UploadRecoveryWorker worker;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void batchReclaimsAbandonedAttemptButPreservesActiveUpload()
            throws Exception {

        UUID abandonedAttempt = UUID.randomUUID();
        UUID abandonedObject = UUID.randomUUID();
        String abandonedKey = abandonedObject + "/original.pdf";

        UUID activeAttempt = UUID.randomUUID();
        UUID activeObject = UUID.randomUUID();
        String activeKey = activeObject + "/original.pdf";

        attempts.create(
                abandonedAttempt,
                abandonedObject,
                abandonedKey,
                Duration.ofMinutes(5));

        attempts.create(
                activeAttempt,
                activeObject,
                activeKey,
                Duration.ofMinutes(5));

        Path root = temp.resolve("worker-objects");
        Path abandonedFile = root.resolve(abandonedKey);
        Path activeFile = root.resolve(activeKey);

        Files.createDirectories(abandonedFile.getParent());
        Files.createDirectories(activeFile.getParent());

        Files.writeString(abandonedFile, "abandoned-original");
        Files.writeString(activeFile, "active-original");

        assertThat(attempts.abandon(abandonedAttempt, 1)).isTrue();

        var result = worker.runBatch();

        assertThat(result.reclaimed()).isEqualTo(1);
        assertThat(result.failed()).isZero();

        assertThat(Files.exists(abandonedFile)).isFalse();
        assertThat(Files.readString(activeFile))
                .isEqualTo("active-original");

        assertThat(jdbc.queryForObject("""
                SELECT state
                FROM docgrid.upload_attempt
                WHERE id = ?
                """, String.class, abandonedAttempt))
                .isEqualTo("RECLAIMED");

        assertThat(jdbc.queryForObject("""
                SELECT state
                FROM docgrid.upload_attempt
                WHERE id = ?
                """, String.class, activeAttempt))
                .isEqualTo("STAGING");
    }
    @Test
    void workerTerminalizesExpiredFifthClaimWithoutDeletingOriginal()
            throws Exception {
        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        String storageKey = objectId + "/original.pdf";

        attempts.create(
                attemptId, objectId, storageKey, Duration.ofMinutes(5));

        Path original = temp.resolve("worker-objects")
                .resolve(storageKey);

        Files.createDirectories(original.getParent());
        Files.writeString(original, "exhausted-original");

        assertThat(attempts.abandon(attemptId, 1L)).isTrue();

        for (long token = 2L; token <= 6L; token++) {
            assertThat(attempts.claimForRecovery(
                    attemptId, objectId, storageKey,
                    Duration.ofMinutes(5)))
                    .isEqualTo(token);

            jdbc.update("""
                    UPDATE docgrid.upload_attempt
                    SET lease_expires_at =
                        clock_timestamp() - interval '1 second'
                    WHERE id = ?
                    """, attemptId);
        }

        var first = worker.runBatch();

        assertThat(first.notReclaimed()).isGreaterThanOrEqualTo(1);
        assertThat(first.failed()).isZero();

        var terminal = jdbc.queryForMap("""
                SELECT state, claim_token, cleanup_attempts,
                       recovery_failure_reason,
                       lease_expires_at, next_recovery_at
                FROM docgrid.upload_attempt
                WHERE id = ?
                """, attemptId);

        assertThat(terminal.get("state"))
                .isEqualTo("RECOVERY_FAILED");
        assertThat(((Number) terminal.get("claim_token")).longValue())
                .isEqualTo(6L);
        assertThat(((Number) terminal.get("cleanup_attempts")).intValue())
                .isEqualTo(5);
        assertThat(terminal.get("recovery_failure_reason"))
                .isEqualTo("RECOVERY_LEASE_EXHAUSTED");
        assertThat(terminal.get("lease_expires_at")).isNull();
        assertThat(terminal.get("next_recovery_at")).isNull();

        assertThat(Files.readString(original))
                .isEqualTo("exhausted-original");

        org.mockito.Mockito.verify(
                storage, org.mockito.Mockito.never())
                .deleteOriginalForRecovery(objectId);

        assertThat(attempts.findRecoveryCandidates(100))
                .noneMatch(candidate ->
                        candidate.attemptId().equals(attemptId));

        worker.runBatch();

        assertThat(Files.readString(original))
                .isEqualTo("exhausted-original");

        org.mockito.Mockito.verify(
                storage, org.mockito.Mockito.never())
                .deleteOriginalForRecovery(objectId);
    }
    @Test
    void workerRetriesFailedDeletionWhenEligible() throws Exception {
        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        String storageKey = objectId + "/original.pdf";

        attempts.create(
                attemptId, objectId, storageKey, Duration.ofMinutes(5));

        Path original = temp.resolve("worker-objects")
                .resolve(storageKey);

        Files.createDirectories(original.getParent());
        Files.writeString(original, "worker-retry-original");

        assertThat(attempts.abandon(attemptId, 1L)).isTrue();

        doThrow(new IOException("injected worker cleanup failure"))
                .when(storage)
                .deleteOriginalForRecovery(objectId);

        var first = worker.runBatch();

        assertThat(first.notReclaimed()).isGreaterThanOrEqualTo(1);
        assertThat(Files.readString(original))
                .isEqualTo("worker-retry-original");

        var deferred = jdbc.queryForMap("""
                SELECT state, claim_token, cleanup_attempts,
                       next_recovery_at
                FROM docgrid.upload_attempt
                WHERE id = ?
                """, attemptId);

        assertThat(deferred.get("state"))
                .isEqualTo("RECLAIM_PENDING");
        assertThat(((Number) deferred.get("claim_token")).longValue())
                .isEqualTo(2L);
        assertThat(((Number) deferred.get("cleanup_attempts")).intValue())
                .isEqualTo(1);
        assertThat(deferred.get("next_recovery_at")).isNotNull();

        reset(storage);

        var immediate = worker.runBatch();

        assertThat(immediate.reclaimed()).isZero();

        assertThat(jdbc.queryForObject("""
                SELECT state
                FROM docgrid.upload_attempt
                WHERE id = ?
                """, String.class, attemptId))
                .isEqualTo("RECLAIM_PENDING");

        assertThat(Files.exists(original)).isTrue();

        jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET next_recovery_at =
                    clock_timestamp() - interval '1 second'
                WHERE id = ?
                """, attemptId);

        var retried = worker.runBatch();

        assertThat(retried.reclaimed()).isGreaterThanOrEqualTo(1);
        assertThat(Files.exists(original)).isFalse();

        var reclaimed = jdbc.queryForMap("""
                SELECT state, claim_token, cleanup_attempts
                FROM docgrid.upload_attempt
                WHERE id = ?
                """, attemptId);

        assertThat(reclaimed.get("state")).isEqualTo("RECLAIMED");
        assertThat(((Number) reclaimed.get("claim_token")).longValue())
                .isEqualTo(3L);
        assertThat(((Number) reclaimed.get("cleanup_attempts")).intValue())
                .isEqualTo(2);
    }
}