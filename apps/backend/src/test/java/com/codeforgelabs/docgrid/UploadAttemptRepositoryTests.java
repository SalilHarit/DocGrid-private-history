package com.codeforgelabs.docgrid;

import static org.assertj.core.api.Assertions.*;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.codeforgelabs.docgrid.document.persistence.UploadAttemptRepository;

@ActiveProfiles("dev")
@Import(PostgreSqlMigrationTests.ContainerConfiguration.class)
@SpringBootTest(properties = {
        "DOCGRID_DB_RUNTIME_PASSWORD=test",
        "DOCGRID_DB_MIGRATION_PASSWORD=test",
        "DOCGRID_DEV_PASSWORD=local-upload-fixture"
})
class UploadAttemptRepositoryTests {

    @Autowired
    UploadAttemptRepository attempts;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    PlatformTransactionManager transactionManager;

    @Test
    void discoversBoundedRecoveryCandidatesWithoutMutation() {
        UUID abandoned = UUID.randomUUID();
        UUID expiredReady = UUID.randomUUID();
        UUID expiredRecovery = UUID.randomUUID();
        UUID active = UUID.randomUUID();

        for (UUID id : java.util.List.of(
                abandoned, expiredReady, expiredRecovery, active)) {
            UUID objectId = UUID.randomUUID();
            createAttempt(id, objectId, objectId + "/original.pdf",
                    Duration.ofMinutes(5));
        }

        jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET state = 'ABANDONED',
                    lease_expires_at = NULL,
                    updated_at = created_at
                WHERE id = ?
                """, abandoned);

        jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET state = 'READY',
                    lease_expires_at = created_at - interval '3 seconds'
                WHERE id = ?
                """, expiredReady);

        jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET state = 'RECLAIM_PENDING',
                    lease_expires_at = created_at - interval '2 seconds'
                WHERE id = ?
                """, expiredRecovery);

        var expected = java.util.List.of(
                expiredReady, expiredRecovery, abandoned);

        var before = jdbc.queryForList("""
                SELECT id, state, claim_token, cleanup_attempts
                FROM docgrid.upload_attempt
                WHERE id IN (?, ?, ?, ?)
                ORDER BY id
                """, abandoned, expiredReady, expiredRecovery, active);

        var candidates = attempts.findRecoveryCandidates(3);
        var candidateIds = candidates.stream()
                .map(UploadAttemptRepository.RecoveryCandidate::attemptId)
                .toList();

        assertThat(candidateIds).containsExactlyElementsOf(expected);
        assertThat(candidateIds).doesNotContain(active);

        assertThat(attempts.findRecoveryCandidates(2).stream()
                .map(UploadAttemptRepository.RecoveryCandidate::attemptId)
                .toList())
                .containsExactly(expiredReady, expiredRecovery);

        assertThatThrownBy(() -> attempts.findRecoveryCandidates(0))
                .isInstanceOf(org.springframework.dao.InvalidDataAccessApiUsageException.class);

        assertThatThrownBy(() -> attempts.findRecoveryCandidates(101))
                .isInstanceOf(org.springframework.dao.InvalidDataAccessApiUsageException.class);

        var after = jdbc.queryForList("""
                SELECT id, state, claim_token, cleanup_attempts
                FROM docgrid.upload_attempt
                WHERE id IN (?, ?, ?, ?)
                ORDER BY id
                """, abandoned, expiredReady, expiredRecovery, active);

        assertThat(after).isEqualTo(before);
    }
    @Test
    void excludesTerminalActiveAndExhaustedRecoveryAttempts() {
        UUID published = UUID.randomUUID();
        UUID reclaimed = UUID.randomUUID();
        UUID activeStaging = UUID.randomUUID();
        UUID activeReady = UUID.randomUUID();
        UUID activeRecovery = UUID.randomUUID();
        UUID exhausted = UUID.randomUUID();
        UUID eligible = UUID.randomUUID();

        var ids = java.util.List.of(
                published,
                reclaimed,
                activeStaging,
                activeReady,
                activeRecovery,
                exhausted,
                eligible);

        for (UUID id : ids) {
            UUID objectId = UUID.randomUUID();
            createAttempt(
                    id,
                    objectId,
                    objectId + "/original.pdf",
                    Duration.ofMinutes(5));
        }

        jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET state = 'PUBLISHED',
                    published_at = clock_timestamp()
                WHERE id = ?
                """, published);

        jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET state = 'RECLAIMED'
                WHERE id = ?
                """, reclaimed);

        jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET state = 'READY'
                WHERE id = ?
                """, activeReady);

        jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET state = 'RECLAIM_PENDING'
                WHERE id = ?
                """, activeRecovery);

        jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET state = 'ABANDONED',
                    lease_expires_at = NULL,
                    claim_token = 9223372036854775807
                WHERE id = ?
                """, exhausted);

        jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET state = 'STAGING',
                    lease_expires_at = clock_timestamp() - interval '1 second'
                WHERE id = ?
                """, eligible);

        var discovered = attempts.findRecoveryCandidates(100)
                .stream()
                .map(UploadAttemptRepository.RecoveryCandidate::attemptId)
                .toList();

        assertThat(discovered).contains(eligible);

        assertThat(discovered).doesNotContain(
                published,
                reclaimed,
                activeStaging,
                activeReady,
                activeRecovery,
                exhausted);
    }
    @Test
    void createsStagingAttemptAndFencesReadyTransition() {
        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        String key = objectId + "/original.pdf";

        createAttempt(attemptId, objectId, key, Duration.ofMinutes(5));

        assertThat(state(attemptId)).isEqualTo("STAGING");
        assertThat(attempts.markReady(attemptId, 2)).isFalse();
        assertThat(state(attemptId)).isEqualTo("STAGING");

        assertThat(attempts.markReady(attemptId, 1)).isTrue();
        assertThat(state(attemptId)).isEqualTo("READY");

        assertThat(attempts.markReady(attemptId, 1)).isFalse();
    }

    @Test
    void rejectsPublicationOutsideTransaction() {
        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        String key = objectId + "/original.pdf";

        createAttempt(attemptId, objectId, key, Duration.ofMinutes(5));
        assertThat(attempts.markReady(attemptId, 1)).isTrue();

        assertThatThrownBy(() -> attempts.publish(attemptId, objectId, key, 1))
                .isInstanceOf(org.springframework.dao.InvalidDataAccessApiUsageException.class)
                .hasMessageContaining("active metadata transaction");

        assertThat(state(attemptId)).isEqualTo("READY");
    }

    @Test
    void rollsBackPublicationWithCallerTransaction() {
        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        String key = objectId + "/original.pdf";

        createAttempt(attemptId, objectId, key, Duration.ofMinutes(5));
        assertThat(attempts.markReady(attemptId, 1)).isTrue();

        var transaction = new TransactionTemplate(transactionManager);

        transaction.execute(status -> {
            assertThat(attempts.publish(attemptId, objectId, key, 1)).isTrue();
            assertThat(state(attemptId)).isEqualTo("PUBLISHED");
            status.setRollbackOnly();
            return null;
        });

        assertThat(state(attemptId)).isEqualTo("READY");

        transaction.execute(status -> {
            assertThat(attempts.publish(attemptId, objectId, key, 1)).isTrue();
            return null;
        });

        assertThat(state(attemptId)).isEqualTo("PUBLISHED");
    }

    @Test
    void expiredLeasePreventsReadyTransition() {
        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        String key = objectId + "/original.pdf";

        createAttempt(attemptId, objectId, key, Duration.ofMinutes(5));

        jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET lease_expires_at = clock_timestamp() - interval '1 second'
                WHERE id = ?
                """, attemptId);

        assertThat(attempts.markReady(attemptId, 1)).isFalse();
        assertThat(state(attemptId)).isEqualTo("STAGING");
    }

    @Test
    void expiredLeaseAndStaleClaimPreventPublication() {
        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        String key = objectId + "/original.pdf";

        createAttempt(attemptId, objectId, key, Duration.ofMinutes(5));
        assertThat(attempts.markReady(attemptId, 1)).isTrue();

        var transaction = new TransactionTemplate(transactionManager);

        transaction.execute(status -> {
            assertThat(attempts.publish(attemptId, objectId, key, 2)).isFalse();
            assertThat(attempts.publish(attemptId, UUID.randomUUID(), key, 1)).isFalse();
            assertThat(attempts.publish(attemptId, objectId, "wrong/original.pdf", 1)).isFalse();
            return null;
        });

        jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET lease_expires_at = clock_timestamp() - interval '1 second'
                WHERE id = ?
                """, attemptId);

        transaction.execute(status -> {
            assertThat(attempts.publish(attemptId, objectId, key, 1)).isFalse();
            return null;
        });

        assertThat(state(attemptId)).isEqualTo("READY");
    }
    @Test
    void abandonsReadyAttemptWithMatchingClaim() {
        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        String key = objectId + "/original.pdf";

        createAttempt(attemptId, objectId, key, Duration.ofMinutes(5));

        assertThat(attempts.markReady(attemptId, 1)).isTrue();
        assertThat(attempts.abandon(attemptId, 1)).isTrue();

        assertThat(state(attemptId)).isEqualTo("ABANDONED");
        assertThat(attempts.markReady(attemptId, 1)).isFalse();

        var transaction = new TransactionTemplate(transactionManager);

        transaction.execute(status -> {
            assertThat(attempts.publish(attemptId, objectId, key, 1)).isFalse();
            return null;
        });

        assertThat(attempts.abandon(attemptId, 1)).isFalse();
    }

    @Test
    void rejectsStaleAbandonmentClaim() {
        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        String key = objectId + "/original.pdf";

        createAttempt(attemptId, objectId, key, Duration.ofMinutes(5));

        assertThat(attempts.abandon(attemptId, 2)).isFalse();
        assertThat(state(attemptId)).isEqualTo("STAGING");

        assertThat(attempts.abandon(attemptId, 1)).isTrue();
        assertThat(state(attemptId)).isEqualTo("ABANDONED");
    }
    @Test
    void recoveryClaimFencesExpiredUploaderAndCompetingWorker() {
        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        String key = objectId + "/original.pdf";

        createAttempt(attemptId, objectId, key, Duration.ofMinutes(5));

        jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET lease_expires_at = clock_timestamp() - interval '1 second'
                WHERE id = ?
                """, attemptId);

        Long recoveryToken = attempts.claimForRecovery(
                attemptId, Duration.ofMinutes(5));

        assertThat(recoveryToken).isEqualTo(2L);
        assertThat(state(attemptId)).isEqualTo("RECLAIM_PENDING");

        assertThat(attempts.claimForRecovery(
                attemptId, Duration.ofMinutes(5))).isNull();

        assertThat(attempts.markReady(attemptId, 1)).isFalse();
        assertThat(attempts.abandon(attemptId, 1)).isFalse();

        Long storedToken = jdbc.queryForObject("""
                SELECT claim_token
                FROM docgrid.upload_attempt
                WHERE id = ?
                """, Long.class, attemptId);

        assertThat(storedToken).isEqualTo(2L);
    }
    @Test
    void concurrentRecoveryClaimsHaveExactlyOneWinner() throws Exception {
        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();

        createAttempt(attemptId, objectId,
                objectId + "/original.pdf", Duration.ofMinutes(5));

        jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET lease_expires_at = clock_timestamp() - interval '1 second'
                WHERE id = ?
                """, attemptId);

        var ready = new java.util.concurrent.CountDownLatch(2);
        var start = new java.util.concurrent.CountDownLatch(1);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);

        try {
            java.util.concurrent.Callable<Long> claim = () -> {
                ready.countDown();
                if (!start.await(10, java.util.concurrent.TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Recovery start timed out");
                }
                return attempts.claimForRecovery(
                        attemptId, Duration.ofMinutes(5));
            };

            var first = pool.submit(claim);
            var second = pool.submit(claim);

            assertThat(ready.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    .isTrue();
            start.countDown();

            Long a = first.get(15, java.util.concurrent.TimeUnit.SECONDS);
            Long b = second.get(15, java.util.concurrent.TimeUnit.SECONDS);

            assertThat(java.util.stream.Stream.of(a, b)
                    .filter(java.util.Objects::nonNull).count()).isEqualTo(1);
            assertThat(a != null ? a : b).isEqualTo(2L);
            assertThat(state(attemptId)).isEqualTo("RECLAIM_PENDING");
        } finally {
            start.countDown();
            pool.shutdownNow();
        }
    }
    @Test
    void expiredRecoveryClaimCanBeReacquiredWithNewToken() {
        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();

        createAttempt(attemptId, objectId,
                objectId + "/original.pdf", Duration.ofMinutes(5));

        jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET lease_expires_at = clock_timestamp() - interval '1 second'
                WHERE id = ?
                """, attemptId);

        assertThat(attempts.claimForRecovery(
                attemptId, Duration.ofMinutes(5))).isEqualTo(2L);

        assertThat(attempts.claimForRecovery(
                attemptId, Duration.ofMinutes(5))).isNull();

        jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET lease_expires_at = clock_timestamp() - interval '1 second'
                WHERE id = ?
                """, attemptId);

        assertThat(attempts.claimForRecovery(
                attemptId, Duration.ofMinutes(5))).isEqualTo(3L);

        assertThat(state(attemptId)).isEqualTo("RECLAIM_PENDING");

        Long storedToken = jdbc.queryForObject("""
                SELECT claim_token
                FROM docgrid.upload_attempt
                WHERE id = ?
                """, Long.class, attemptId);

        assertThat(storedToken).isEqualTo(3L);
    }
    @Test
    void recoveryCannotClaimPublishedOrReclaimedAttempts() {
        UUID publishedId = UUID.randomUUID();
        UUID publishedObject = UUID.randomUUID();
        String publishedKey = publishedObject + "/original.pdf";

        createAttempt(publishedId, publishedObject,
                publishedKey, Duration.ofMinutes(5));
        assertThat(attempts.markReady(publishedId, 1)).isTrue();

        new TransactionTemplate(transactionManager).execute(status -> {
            assertThat(attempts.publish(
                    publishedId, publishedObject, publishedKey, 1)).isTrue();
            return null;
        });

        assertThat(attempts.claimForRecovery(
                publishedId, Duration.ofMinutes(5))).isNull();
        assertThat(state(publishedId)).isEqualTo("PUBLISHED");

        UUID reclaimedId = UUID.randomUUID();
        UUID reclaimedObject = UUID.randomUUID();

        createAttempt(reclaimedId, reclaimedObject,
                reclaimedObject + "/original.pdf", Duration.ofMinutes(5));

        jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET state = 'RECLAIMED',
                    lease_expires_at = NULL,
                    updated_at = clock_timestamp()
                WHERE id = ?
                """, reclaimedId);

        assertThat(attempts.claimForRecovery(
                reclaimedId, Duration.ofMinutes(5))).isNull();
        assertThat(state(reclaimedId)).isEqualTo("RECLAIMED");
    }
    @Test
    void recoveryFinalizationRequiresCurrentUnexpiredClaimAndTransaction() {
        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();

        createAttempt(attemptId, objectId,
                objectId + "/original.pdf", Duration.ofMinutes(5));

        assertThat(attempts.abandon(attemptId, 1)).isTrue();

        Long firstToken = attempts.claimForRecovery(
                attemptId, Duration.ofMinutes(5));

        assertThat(firstToken).isEqualTo(2L);

        assertThatThrownBy(() -> attempts.markReclaimed(attemptId, firstToken))
                .isInstanceOf(
                        org.springframework.dao.InvalidDataAccessApiUsageException.class)
                .hasMessageContaining("active transaction");

        var transaction = new TransactionTemplate(transactionManager);

        transaction.execute(status -> {
            assertThat(attempts.markReclaimed(attemptId, 1)).isFalse();
            assertThat(state(attemptId)).isEqualTo("RECLAIM_PENDING");
            return null;
        });

        jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET lease_expires_at = clock_timestamp() - interval '1 second'
                WHERE id = ?
                """, attemptId);

        transaction.execute(status -> {
            assertThat(attempts.markReclaimed(attemptId, firstToken)).isFalse();
            return null;
        });

        Long currentToken = attempts.claimForRecovery(
                attemptId, Duration.ofMinutes(5));

        assertThat(currentToken).isEqualTo(3L);

        transaction.execute(status -> {
            assertThat(attempts.markReclaimed(attemptId, firstToken)).isFalse();
            assertThat(attempts.markReclaimed(attemptId, currentToken)).isTrue();
            return null;
        });

        assertThat(state(attemptId)).isEqualTo("RECLAIMED");

        assertThat(attempts.claimForRecovery(
                attemptId, Duration.ofMinutes(5))).isNull();

        transaction.execute(status -> {
            assertThat(attempts.markReclaimed(attemptId, currentToken)).isFalse();
            return null;
        });
    }
    private String state(UUID attemptId) {
        return jdbc.queryForObject("""
                SELECT state
                FROM docgrid.upload_attempt
                WHERE id = ?
                """, String.class, attemptId);
    }

    @Test
    void recoveryClaimWaitsForUploaderRowLock() throws Exception {
        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();

        createAttempt(attemptId, objectId,
                objectId + "/original.pdf", Duration.ofMinutes(5));

        jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET lease_expires_at = clock_timestamp() - interval '1 second'
                WHERE id = ?
                """, attemptId);

        var rowLocked = new java.util.concurrent.CountDownLatch(1);
        var releaseRow = new java.util.concurrent.CountDownLatch(1);
        var recoveryStarted = new java.util.concurrent.CountDownLatch(1);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);

        try {
            var holder = pool.submit(() -> {
                new TransactionTemplate(transactionManager).execute(status -> {
                    jdbc.queryForObject("""
                            SELECT claim_token
                            FROM docgrid.upload_attempt
                            WHERE id = ?
                            FOR UPDATE
                            """, Long.class, attemptId);

                    rowLocked.countDown();

                    try {
                        if (!releaseRow.await(10,
                                java.util.concurrent.TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Row release timed out");
                        }
                    } catch (InterruptedException failure) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(failure);
                    }

                    return null;
                });
                return null;
            });

            assertThat(rowLocked.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    .isTrue();

            var recovery = pool.submit(() -> {
                recoveryStarted.countDown();
                return attempts.claimForRecovery(
                        attemptId, Duration.ofMinutes(5));
            });

            assertThat(recoveryStarted.await(5,
                    java.util.concurrent.TimeUnit.SECONDS)).isTrue();

            boolean observedLockWait = false;
            long deadline = System.nanoTime()
                    + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);

            while (System.nanoTime() < deadline) {
                Integer waiting = jdbc.queryForObject("""
                        SELECT count(*)::integer
                        FROM pg_stat_activity
                        WHERE datname = current_database()
                          AND pid <> pg_backend_pid()
                          AND wait_event_type = 'Lock'
                          AND query LIKE '%UPDATE docgrid.upload_attempt%'
                          AND query LIKE '%RECLAIM_PENDING%'
                        """, Integer.class);

                if (waiting != null && waiting > 0) {
                    observedLockWait = true;
                    break;
                }

                Thread.sleep(25);
            }

            assertThat(observedLockWait)
                    .as("Recovery must be observed waiting on a PostgreSQL lock")
                    .isTrue();

            assertThat(recovery.isDone()).isFalse();

            releaseRow.countDown();

            holder.get(15, java.util.concurrent.TimeUnit.SECONDS);

            assertThat(recovery.get(15,
                    java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(2L);
        } finally {
            releaseRow.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void promotionFencingRequiresTransactionAndValidClaim() {
        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        String key = objectId + "/original.pdf";

        createAttempt(attemptId, objectId, key, Duration.ofMinutes(5));

        assertThatThrownBy(() ->
                attempts.lockActiveStagingClaim(attemptId, objectId, key, 1))
                .isInstanceOf(org.springframework.dao.InvalidDataAccessApiUsageException.class)
                .hasMessageContaining("active transaction");

        var transaction = new TransactionTemplate(transactionManager);

        transaction.execute(status -> {
            assertThat(attempts.lockActiveStagingClaim(
                    attemptId, objectId, key, 1)).isTrue();

            assertThat(attempts.lockActiveStagingClaim(
                    attemptId, objectId, key, 2)).isFalse();

            assertThat(attempts.lockActiveStagingClaim(
                    attemptId, UUID.randomUUID(), key, 1)).isFalse();

            assertThat(attempts.lockActiveStagingClaim(
                    attemptId, objectId, "wrong/original.pdf", 1)).isFalse();

            return null;
        });

        jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET lease_expires_at = clock_timestamp() - interval '1 second'
                WHERE id = ?
                """, attemptId);

        transaction.execute(status -> {
            assertThat(attempts.lockActiveStagingClaim(
                    attemptId, objectId, key, 1)).isFalse();
            return null;
        });

        assertThat(state(attemptId)).isEqualTo("STAGING");
    }

    @Test
    void recoveryWaitsForActivePromotionClaim() throws Exception {
        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        String key = objectId + "/original.pdf";

        createAttempt(attemptId, objectId, key, Duration.ofSeconds(2));

        var locked = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);

        try {
            var uploader = pool.submit(() -> {
                new TransactionTemplate(transactionManager).execute(status -> {
                    assertThat(attempts.lockActiveStagingClaim(
                            attemptId, objectId, key, 1)).isTrue();


                    locked.countDown();

                    try {
                        if (!release.await(10,
                                java.util.concurrent.TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Release timed out");
                        }
                    } catch (InterruptedException failure) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(failure);
                    }

                    return null;
                });
                return null;
            });

            assertThat(locked.await(10,
                    java.util.concurrent.TimeUnit.SECONDS)).isTrue();

            boolean expired = false;
            long expiryDeadline = System.nanoTime()
                    + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);

            while (System.nanoTime() < expiryDeadline) {
                expired = Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT lease_expires_at <= clock_timestamp()
                        FROM docgrid.upload_attempt
                        WHERE id = ?
                        """, Boolean.class, attemptId));

                if (expired) {
                    break;
                }

                Thread.sleep(25);
            }

            assertThat(expired)
                    .as("Upload lease must expire before recovery starts")
                    .isTrue();

            var recovery = pool.submit(() ->
                    attempts.claimForRecovery(attemptId, Duration.ofMinutes(5)));

            boolean observedWait = false;
            long deadline = System.nanoTime()
                    + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);

            while (System.nanoTime() < deadline) {
                Integer waiting = jdbc.queryForObject("""
                        SELECT count(*)::integer
                        FROM pg_stat_activity
                        WHERE datname = current_database()
                          AND pid <> pg_backend_pid()
                          AND wait_event_type = 'Lock'
                          AND query LIKE '%UPDATE docgrid.upload_attempt%'
                          AND query LIKE '%RECLAIM_PENDING%'
                        """, Integer.class);

                if (waiting != null && waiting > 0) {
                    observedWait = true;
                    break;
                }

                Thread.sleep(25);
            }

            assertThat(observedWait)
                    .as("Recovery must wait for the promotion claim transaction")
                    .isTrue();

            assertThat(recovery.isDone()).isFalse();

            release.countDown();

            uploader.get(15, java.util.concurrent.TimeUnit.SECONDS);

            assertThat(recovery.get(15,
                    java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(2L);
            assertThat(state(attemptId)).isEqualTo("RECLAIM_PENDING");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    private final java.util.List<UUID> ownedAttemptIds =
            new java.util.ArrayList<>();

    private void createAttempt(
            UUID attemptId,
            UUID objectId,
            String storageKey,
            Duration lease) {
        attempts.create(attemptId, objectId, storageKey, lease);
        ownedAttemptIds.add(attemptId);
    }


    @Test
    void deferredRecoveryIsExcludedFromDiscoveryAndBothClaimPaths() {
        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        String key = objectId + "/original.pdf";

        createAttempt(attemptId, objectId, key, Duration.ofMinutes(5));

        jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET state = 'ABANDONED',
                    lease_expires_at = NULL,
                    next_recovery_at = clock_timestamp() + interval '1 hour',
                    updated_at = clock_timestamp()
                WHERE id = ?
                """, attemptId);

        assertThat(attempts.findRecoveryCandidates(100))
                .noneMatch(candidate -> candidate.attemptId().equals(attemptId));

        assertThat(attempts.claimForRecovery(
                attemptId, Duration.ofMinutes(5))).isNull();

        assertThat(attempts.claimForRecovery(
                attemptId, objectId, key, Duration.ofMinutes(5))).isNull();

        var counters = jdbc.queryForMap("""
                SELECT claim_token, cleanup_attempts
                FROM docgrid.upload_attempt
                WHERE id = ?
                """, attemptId);

        assertThat(((Number) counters.get("claim_token")).longValue())
                .isEqualTo(1L);
        assertThat(((Number) counters.get("cleanup_attempts")).intValue())
                .isZero();

        jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET next_recovery_at = clock_timestamp() - interval '1 second'
                WHERE id = ?
                """, attemptId);

        assertThat(attempts.findRecoveryCandidates(100))
                .anyMatch(candidate -> candidate.attemptId().equals(attemptId));

        assertThat(attempts.claimForRecovery(
                attemptId, objectId, key, Duration.ofMinutes(5)))
                .isEqualTo(2L);

        assertThat(state(attemptId)).isEqualTo("RECLAIM_PENDING");
    }
    @Test
    void currentRecoveryClaimCanScheduleRetryButStaleClaimCannot() {
        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        String key = objectId + "/original.pdf";

        createAttempt(attemptId, objectId, key, Duration.ofMinutes(5));

        assertThat(attempts.abandon(attemptId, 1L)).isTrue();

        Long token = attempts.claimForRecovery(
                attemptId, objectId, key, Duration.ofMinutes(5));

        assertThat(token).isEqualTo(2L);

        assertThat(attempts.scheduleRecoveryRetry(
                attemptId, 1L, Duration.ofMinutes(10))).isFalse();

        assertThat(attempts.scheduleRecoveryRetry(
                attemptId, token, Duration.ofMinutes(10))).isTrue();

        assertThat(attempts.scheduleRecoveryRetry(
                attemptId, token, Duration.ofMinutes(20))).isFalse();

        var row = jdbc.queryForMap("""
                SELECT state, claim_token, cleanup_attempts,
                       next_recovery_at, lease_expires_at
                FROM docgrid.upload_attempt
                WHERE id = ?
                """, attemptId);

        assertThat(row.get("state")).isEqualTo("RECLAIM_PENDING");
        assertThat(((Number) row.get("claim_token")).longValue())
                .isEqualTo(2L);
        assertThat(((Number) row.get("cleanup_attempts")).intValue())
                .isEqualTo(1);
        assertThat(row.get("next_recovery_at")).isNotNull();

        assertThat(attempts.findRecoveryCandidates(100))
                .noneMatch(candidate -> candidate.attemptId().equals(attemptId));

        assertThat(attempts.claimForRecovery(
                attemptId, objectId, key, Duration.ofMinutes(5)))
                .isNull();

        jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET next_recovery_at = clock_timestamp() - interval '1 second'
                WHERE id = ?
                """, attemptId);

        assertThat(attempts.claimForRecovery(
                attemptId, objectId, key, Duration.ofMinutes(5)))
                .isEqualTo(3L);
    }
    @Test
    void terminalRecoveryFailureRejectsStaleClaimsAndFutureDiscovery() {
        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        String storageKey = objectId + "/original.pdf";

        createAttempt(
                attemptId, objectId, storageKey, Duration.ofMinutes(5));

        assertThat(attempts.abandon(attemptId, 1L)).isTrue();

        Long token = attempts.claimForRecovery(
                attemptId, objectId, storageKey, Duration.ofMinutes(5));

        assertThat(token).isEqualTo(2L);

        assertThatThrownBy(() ->
                attempts.markRecoveryFailed(attemptId, token, null))
                .isInstanceOf(
                        org.springframework.dao.InvalidDataAccessApiUsageException.class)
                .hasMessageContaining("must not be blank");

        assertThatThrownBy(() ->
                attempts.markRecoveryFailed(attemptId, token, "  "))
                .isInstanceOf(
                        org.springframework.dao.InvalidDataAccessApiUsageException.class)
                .hasMessageContaining("must not be blank");

        assertThat(attempts.markRecoveryFailed(
                attemptId, 1L, "IO_RETRY_EXHAUSTED"))
                .isFalse();

        assertThat(state(attemptId)).isEqualTo("RECLAIM_PENDING");

        assertThat(attempts.markRecoveryFailed(
                attemptId, token, "IO_RETRY_EXHAUSTED"))
                .isTrue();

        var row = jdbc.queryForMap("""
                SELECT state, claim_token, cleanup_attempts,
                       lease_expires_at, next_recovery_at,
                       recovery_failure_reason
                FROM docgrid.upload_attempt
                WHERE id = ?
                """, attemptId);

        assertThat(row.get("state")).isEqualTo("RECOVERY_FAILED");
        assertThat(((Number) row.get("claim_token")).longValue())
                .isEqualTo(2L);
        assertThat(((Number) row.get("cleanup_attempts")).intValue())
                .isEqualTo(1);
        assertThat(row.get("lease_expires_at")).isNull();
        assertThat(row.get("next_recovery_at")).isNull();
        assertThat(row.get("recovery_failure_reason"))
                .isEqualTo("IO_RETRY_EXHAUSTED");

        assertThat(attempts.markRecoveryFailed(
                attemptId, token, "IO_RETRY_EXHAUSTED"))
                .isFalse();

        assertThat(attempts.findRecoveryCandidates(100))
                .noneMatch(candidate ->
                        candidate.attemptId().equals(attemptId));

        assertThat(attempts.claimForRecovery(
                attemptId, Duration.ofMinutes(5))).isNull();

        assertThat(attempts.claimForRecovery(
                attemptId, objectId, storageKey,
                Duration.ofMinutes(5))).isNull();
    }
    @Test
    void fifthRecoveryClaimIsFinalButRemainsDiscoverableAfterExpiry() {
        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        String key = objectId + "/original.pdf";

        createAttempt(attemptId, objectId, key, Duration.ofMinutes(5));
        assertThat(attempts.abandon(attemptId, 1L)).isTrue();

        for (long expectedToken = 2L; expectedToken <= 6L; expectedToken++) {
            Long token = attempts.claimForRecovery(
                    attemptId, objectId, key, Duration.ofMinutes(5));

            assertThat(token).isEqualTo(expectedToken);

            jdbc.update("""
                    UPDATE docgrid.upload_attempt
                    SET lease_expires_at = clock_timestamp() - interval '1 second'
                    WHERE id = ?
                    """, attemptId);
        }

        Integer count = jdbc.queryForObject("""
                SELECT cleanup_attempts
                FROM docgrid.upload_attempt
                WHERE id = ?
                """, Integer.class, attemptId);

        assertThat(count).isEqualTo(5);

        assertThat(attempts.claimForRecovery(
                attemptId, Duration.ofMinutes(5))).isNull();

        assertThat(attempts.claimForRecovery(
                attemptId, objectId, key, Duration.ofMinutes(5))).isNull();

        assertThat(attempts.findRecoveryCandidates(100))
                .anyMatch(candidate -> candidate.attemptId().equals(attemptId));
    }
    @Test
    void expiredFifthClaimIsTerminalizedWithoutAnotherClaim() {
        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        String key = objectId + "/original.pdf";

        createAttempt(attemptId, objectId, key, Duration.ofMinutes(5));
        assertThat(attempts.abandon(attemptId, 1L)).isTrue();

        for (long expectedToken = 2L; expectedToken <= 6L; expectedToken++) {
            assertThat(attempts.claimForRecovery(
                    attemptId, objectId, key, Duration.ofMinutes(5)))
                    .isEqualTo(expectedToken);

            if (expectedToken < 6L) {
                jdbc.update("""
                        UPDATE docgrid.upload_attempt
                        SET lease_expires_at = clock_timestamp() - interval '1 second'
                        WHERE id = ?
                        """, attemptId);
            }
        }

        // The fifth claim still has an active lease.
        assertThat(attempts.reconcileExpiredExhaustedClaim(attemptId))
                .isFalse();

        assertThat(state(attemptId)).isEqualTo("RECLAIM_PENDING");

        // Simulate worker crash followed by lease expiry.
        jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET lease_expires_at = clock_timestamp() - interval '1 second'
                WHERE id = ?
                """, attemptId);

        assertThat(attempts.reconcileExpiredExhaustedClaim(attemptId))
                .isTrue();

        // Reconciliation is idempotent.
        assertThat(attempts.reconcileExpiredExhaustedClaim(attemptId))
                .isFalse();

        var row = jdbc.queryForMap("""
                SELECT state, claim_token, cleanup_attempts,
                       recovery_failure_reason,
                       lease_expires_at, next_recovery_at
                FROM docgrid.upload_attempt
                WHERE id = ?
                """, attemptId);

        assertThat(row.get("state")).isEqualTo("RECOVERY_FAILED");
        assertThat(((Number) row.get("claim_token")).longValue())
                .isEqualTo(6L);
        assertThat(((Number) row.get("cleanup_attempts")).intValue())
                .isEqualTo(5);
        assertThat(row.get("recovery_failure_reason"))
                .isEqualTo("RECOVERY_LEASE_EXHAUSTED");
        assertThat(row.get("lease_expires_at")).isNull();
        assertThat(row.get("next_recovery_at")).isNull();

        assertThat(attempts.findRecoveryCandidates(100))
                .noneMatch(candidate -> candidate.attemptId().equals(attemptId));

        assertThat(attempts.claimForRecovery(
                attemptId, objectId, key, Duration.ofMinutes(5)))
                .isNull();
    }
    @Test
    void atomicIoFailureUsesBoundedBackoffAndFencesStaleClaims() {
        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        String key = objectId + "/original.pdf";

        createAttempt(attemptId, objectId, key, Duration.ofMinutes(5));
        assertThat(attempts.abandon(attemptId, 1L)).isTrue();

        for (int claimNumber = 1; claimNumber <= 5; claimNumber++) {
            Long token = attempts.claimForRecovery(
                    attemptId, objectId, key, Duration.ofMinutes(5));

            assertThat(token).isEqualTo(claimNumber + 1L);

            assertThat(attempts.recordRecoveryIoFailure(
                    attemptId, token - 1L))
                    .isEqualTo(
                            UploadAttemptRepository.RecoveryFailureOutcome
                                    .STALE_CLAIM);

            var before = jdbc.queryForMap("""
                    SELECT state, claim_token, cleanup_attempts,
                           next_recovery_at, lease_expires_at
                    FROM docgrid.upload_attempt
                    WHERE id = ?
                    """, attemptId);

            assertThat(before.get("state")).isEqualTo("RECLAIM_PENDING");
            assertThat(((Number) before.get("claim_token")).longValue())
                    .isEqualTo(token);
            assertThat(((Number) before.get("cleanup_attempts")).intValue())
                    .isEqualTo(claimNumber);

            var outcome = attempts.recordRecoveryIoFailure(
                    attemptId, token);

            var expected = claimNumber == 5
                    ? UploadAttemptRepository.RecoveryFailureOutcome
                            .TERMINALIZED
                    : UploadAttemptRepository.RecoveryFailureOutcome
                            .RETRY_SCHEDULED;

            assertThat(outcome).isEqualTo(expected);

            var row = jdbc.queryForMap("""
                    SELECT state, claim_token, cleanup_attempts,
                           recovery_failure_reason,
                           next_recovery_at, lease_expires_at,
                           EXTRACT(EPOCH FROM (
                               next_recovery_at - clock_timestamp()
                           )) AS seconds_until_retry
                    FROM docgrid.upload_attempt
                    WHERE id = ?
                    """, attemptId);

            assertThat(((Number) row.get("claim_token")).longValue())
                    .isEqualTo(token);
            assertThat(((Number) row.get("cleanup_attempts")).intValue())
                    .isEqualTo(claimNumber);

            assertThat(attempts.recordRecoveryIoFailure(
                    attemptId, token))
                    .isEqualTo(
                            UploadAttemptRepository.RecoveryFailureOutcome
                                    .STALE_CLAIM);

            if (claimNumber == 5) {
                assertThat(row.get("state")).isEqualTo("RECOVERY_FAILED");
                assertThat(row.get("recovery_failure_reason"))
                        .isEqualTo("IO_RETRY_EXHAUSTED");
                assertThat(row.get("next_recovery_at")).isNull();
                assertThat(row.get("lease_expires_at")).isNull();
                break;
            }

            assertThat(row.get("state")).isEqualTo("RECLAIM_PENDING");
            assertThat(row.get("recovery_failure_reason")).isNull();
            assertThat(row.get("next_recovery_at")).isNotNull();

            double remainingSeconds =
                    ((Number) row.get("seconds_until_retry")).doubleValue();

            double expectedSeconds = 60.0 * (1 << (claimNumber - 1));

            assertThat(remainingSeconds)
                    .isBetween(expectedSeconds - 10.0, expectedSeconds);

            assertThat(attempts.claimForRecovery(
                    attemptId, objectId, key, Duration.ofMinutes(5)))
                    .isNull();

            jdbc.update("""
                    UPDATE docgrid.upload_attempt
                    SET next_recovery_at =
                        clock_timestamp() - interval '1 second'
                    WHERE id = ?
                    """, attemptId);
        }

        assertThat(attempts.findRecoveryCandidates(100))
                .noneMatch(candidate ->
                        candidate.attemptId().equals(attemptId));

        assertThat(attempts.claimForRecovery(
                attemptId, objectId, key, Duration.ofMinutes(5)))
                .isNull();

        // Independently verify that an expired active claim is fenced.
        UUID expiredAttempt = UUID.randomUUID();
        UUID expiredObject = UUID.randomUUID();
        String expiredKey = expiredObject + "/original.pdf";

        createAttempt(
                expiredAttempt, expiredObject, expiredKey,
                Duration.ofMinutes(5));

        assertThat(attempts.abandon(expiredAttempt, 1L)).isTrue();

        Long expiredToken = attempts.claimForRecovery(
                expiredAttempt, expiredObject, expiredKey,
                Duration.ofMinutes(5));

        assertThat(expiredToken).isEqualTo(2L);

        jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET lease_expires_at =
                    clock_timestamp() - interval '1 second'
                WHERE id = ?
                """, expiredAttempt);

        assertThat(attempts.recordRecoveryIoFailure(
                expiredAttempt, expiredToken))
                .isEqualTo(
                        UploadAttemptRepository.RecoveryFailureOutcome
                                .STALE_CLAIM);

        var expiredRow = jdbc.queryForMap("""
                SELECT state, claim_token, cleanup_attempts,
                       next_recovery_at, recovery_failure_reason
                FROM docgrid.upload_attempt
                WHERE id = ?
                """, expiredAttempt);

        assertThat(expiredRow.get("state")).isEqualTo("RECLAIM_PENDING");
        assertThat(((Number) expiredRow.get("claim_token")).longValue())
                .isEqualTo(2L);
        assertThat(((Number) expiredRow.get("cleanup_attempts")).intValue())
                .isEqualTo(1);
        assertThat(expiredRow.get("next_recovery_at")).isNull();
        assertThat(expiredRow.get("recovery_failure_reason")).isNull();
    }

    @Test
    void lifecycleTransitionsPreserveTimestampDuringClockRegression() {

        UUID attemptId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        String key = objectId + "/original.pdf";

        createAttempt(
                attemptId, objectId, key,
                Duration.ofMinutes(5));

        // Simulate a previously observed wall-clock time
        // that is ahead of the current database clock.
        assertThat(jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET updated_at =
                    clock_timestamp() + interval '5 minutes'
                WHERE id = ?
                """, attemptId)).isEqualTo(1);

        var futureTimestamp = jdbc.queryForObject("""
                SELECT updated_at
                FROM docgrid.upload_attempt
                WHERE id = ?
                """, java.sql.Timestamp.class, attemptId);

        assertThat(futureTimestamp).isNotNull();

        Runnable verifyTimestamp = () -> {

            var actual = jdbc.queryForObject("""
                    SELECT updated_at
                    FROM docgrid.upload_attempt
                    WHERE id = ?
                    """, java.sql.Timestamp.class, attemptId);

            assertThat(actual).isEqualTo(futureTimestamp);

            assertThat(jdbc.queryForObject("""
                    SELECT updated_at >= created_at
                       AND updated_at > clock_timestamp()
                    FROM docgrid.upload_attempt
                    WHERE id = ?
                    """, Boolean.class, attemptId))
                    .isTrue();
        };

        verifyTimestamp.run();

        // 1. STAGING -> READY
        assertThat(attempts.markReady(attemptId, 1L))
                .isTrue();

        assertThat(state(attemptId)).isEqualTo("READY");
        verifyTimestamp.run();

        // 2. READY -> ABANDONED
        assertThat(attempts.abandon(attemptId, 1L))
                .isTrue();

        assertThat(state(attemptId)).isEqualTo("ABANDONED");
        verifyTimestamp.run();

        // 3. ABANDONED -> RECLAIM_PENDING
        Long firstToken = attempts.claimForRecovery(
                attemptId, objectId, key,
                Duration.ofMinutes(5));

        assertThat(firstToken).isEqualTo(2L);
        assertThat(state(attemptId))
                .isEqualTo("RECLAIM_PENDING");

        verifyTimestamp.run();

        // 4. Schedule recovery retry.
        assertThat(attempts.recordRecoveryIoFailure(
                attemptId, firstToken))
                .isEqualTo(
                        UploadAttemptRepository.RecoveryFailureOutcome
                                .RETRY_SCHEDULED);

        verifyTimestamp.run();

        // Advance retry eligibility without changing the clock.
        assertThat(jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET next_recovery_at =
                    clock_timestamp() - interval '1 second'
                WHERE id = ?
                """, attemptId)).isEqualTo(1);

        Long secondToken = attempts.claimForRecovery(
                attemptId, Duration.ofMinutes(5));

        assertThat(secondToken).isEqualTo(3L);
        verifyTimestamp.run();

        // 5. RECLAIM_PENDING -> RECLAIMED
        new TransactionTemplate(transactionManager)
                .execute(status -> {

                    assertThat(attempts.markReclaimed(
                            attemptId, secondToken))
                            .isTrue();

                    verifyTimestamp.run();

                    return null;
                });

        assertThat(state(attemptId)).isEqualTo("RECLAIMED");
        verifyTimestamp.run();

        var counters = jdbc.queryForMap("""
                SELECT claim_token, cleanup_attempts,
                       lease_expires_at
                FROM docgrid.upload_attempt
                WHERE id = ?
                """, attemptId);

        assertThat(((Number) counters.get("claim_token"))
                .longValue()).isEqualTo(3L);

        assertThat(((Number) counters.get("cleanup_attempts"))
                .intValue()).isEqualTo(2);

        assertThat(counters.get("lease_expires_at")).isNull();
    }

    @AfterEach
    void cleanupOwnedAttempts() {
        for (UUID attemptId : ownedAttemptIds) {
            jdbc.update("""
                    DELETE FROM docgrid.upload_attempt
                    WHERE id = ?
                    """, attemptId);
        }
        ownedAttemptIds.clear();
    }
}