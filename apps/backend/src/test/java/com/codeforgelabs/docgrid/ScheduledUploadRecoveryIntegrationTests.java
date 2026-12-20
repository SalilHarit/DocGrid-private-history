package com.codeforgelabs.docgrid;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.codeforgelabs.docgrid.document.application.UploadRecoveryScheduling;
import com.codeforgelabs.docgrid.document.persistence.UploadAttemptRepository;

@ActiveProfiles("dev")
@Import(PostgreSqlMigrationTests.ContainerConfiguration.class)
@SpringBootTest(properties = {
        "DOCGRID_DB_RUNTIME_PASSWORD=test",
        "DOCGRID_DB_MIGRATION_PASSWORD=test",
        "DOCGRID_DEV_PASSWORD=local-upload-fixture",
        "docgrid.recovery.scheduling.enabled=true",
        "docgrid.recovery.scheduling.initial-delay-ms=100",
        "docgrid.recovery.scheduling.fixed-delay-ms=100"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ScheduledUploadRecoveryIntegrationTests {

    @TempDir
    static Path temp;

    @DynamicPropertySource
    static void storageDirectory(DynamicPropertyRegistry properties) {
        properties.add("docgrid.storage.root",
                () -> temp.resolve("scheduled-objects").toString());
    }

    @Autowired
    UploadAttemptRepository attempts;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    UploadRecoveryScheduling scheduler;

    @Test
    void schedulerAutomaticallyReclaimsAbandonedUpload()
            throws Exception {

        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        String storageKey = objectId + "/original.pdf";

        Path original = temp.resolve("scheduled-objects")
                .resolve(storageKey);

        try {
            assertThat(scheduler).isNotNull();

            attempts.create(
                    attemptId,
                    objectId,
                    storageKey,
                    Duration.ofMinutes(5));

            Files.createDirectories(original.getParent());
            Files.writeString(original, "scheduled-recovery-original");

            assertThat(Files.exists(original)).isTrue();

            assertThat(jdbc.queryForObject("""
                    SELECT state
                    FROM docgrid.upload_attempt
                    WHERE id = ?
                    """, String.class, attemptId))
                    .isEqualTo("STAGING");

            assertThat(attempts.abandon(attemptId, 1L)).isTrue();

            long deadline = System.nanoTime()
                    + Duration.ofSeconds(15).toNanos();

            String observedState = null;

            while (System.nanoTime() < deadline) {
                observedState = jdbc.queryForObject("""
                        SELECT state
                        FROM docgrid.upload_attempt
                        WHERE id = ?
                        """, String.class, attemptId);

                if ("RECLAIMED".equals(observedState)
                        || "RECOVERY_FAILED".equals(observedState)) {
                    break;
                }

                Thread.sleep(50);
            }

            assertThat(observedState)
                    .as("Scheduled recovery must complete within 15 seconds")
                    .isEqualTo("RECLAIMED");

            var terminal = jdbc.queryForMap("""
                    SELECT state, claim_token, cleanup_attempts,
                           lease_expires_at, next_recovery_at,
                           recovery_failure_reason
                    FROM docgrid.upload_attempt
                    WHERE id = ?
                    """, attemptId);

            assertThat(terminal.get("state"))
                    .isEqualTo("RECLAIMED");

            assertThat(((Number) terminal.get("claim_token")).longValue())
                    .isEqualTo(2L);

            assertThat(((Number) terminal.get("cleanup_attempts")).intValue())
                    .isEqualTo(1);

            assertThat(terminal.get("lease_expires_at")).isNull();
            assertThat(terminal.get("next_recovery_at")).isNull();
            assertThat(terminal.get("recovery_failure_reason")).isNull();

            assertThat(Files.notExists(original)).isTrue();
            assertThat(Files.notExists(original.getParent())).isTrue();

            assertThat(attempts.findRecoveryCandidates(100))
                    .noneMatch(candidate ->
                            candidate.attemptId().equals(attemptId));

        } finally {
            jdbc.update("""
                    DELETE FROM docgrid.upload_attempt
                    WHERE id = ?
                      AND state = 'RECLAIMED'
                    """, attemptId);
        }
    }
}
