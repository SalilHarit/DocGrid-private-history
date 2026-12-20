package com.codeforgelabs.docgrid.document.persistence;

import java.time.Duration;
import java.util.UUID;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Repository
@Profile("dev")
public class UploadAttemptRepository {

    private final JdbcTemplate jdbc;

    public UploadAttemptRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void create(UUID attemptId, UUID objectId, String storageKey, Duration lease) {
        validateLease(lease);

        int inserted = jdbc.update("""
                INSERT INTO docgrid.upload_attempt (
                    id, object_id, storage_key, state,
                    claim_token, lease_expires_at
                )
                VALUES (
                    ?, ?, ?, 'STAGING',
                    1, clock_timestamp() + (? * interval '1 millisecond')
                )
                """,
                attemptId, objectId, storageKey, lease.toMillis());

        if (inserted != 1) {
            throw new IllegalStateException("Upload attempt was not created");
        }
    }

    /**
     * Locks an active staging claim for the caller's transaction.
     * The caller must retain this transaction until promotion and READY transition finish.
     */
    public boolean lockActiveStagingClaim(
            UUID attemptId, UUID objectId, String storageKey, long claimToken) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Promotion fencing requires an active transaction");
        }

        var tokens = jdbc.query("""
                SELECT claim_token
                FROM docgrid.upload_attempt
                WHERE id = ?
                  AND object_id = ?
                  AND storage_key = ?
                  AND state = 'STAGING'
                  AND claim_token = ?
                  AND lease_expires_at > clock_timestamp()
                FOR UPDATE
                """,
                (rs, rowNum) -> rs.getLong("claim_token"),
                attemptId, objectId, storageKey, claimToken);

        return tokens.size() == 1;
    }
    public boolean markReady(UUID attemptId, long claimToken) {
        return jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET state = 'READY',
                    updated_at = GREATEST(updated_at, clock_timestamp())
                WHERE id = ?
                  AND state = 'STAGING'
                  AND claim_token = ?
                  AND lease_expires_at > clock_timestamp()
                """,
                attemptId, claimToken) == 1;
    }

    /**
     * Must be invoked inside the transaction that inserts document metadata.
     * This method does not create or commit a transaction.
     */
    public boolean publish(UUID attemptId, UUID objectId, String storageKey, long claimToken) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Publishing requires an active metadata transaction");
        }

        return jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET state = 'PUBLISHED',
                    published_at = clock_timestamp(),
                    updated_at = GREATEST(updated_at, clock_timestamp())
                WHERE id = ?
                  AND object_id = ?
                  AND storage_key = ?
                  AND state = 'READY'
                  AND claim_token = ?
                  AND lease_expires_at > clock_timestamp()
                """,
                attemptId, objectId, storageKey, claimToken) == 1;
    }

    /**
     * Records a failed upload before filesystem cleanup is attempted.
     * This operation does not delete any files.
     */
    public boolean abandon(UUID attemptId, long claimToken) {
        return jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET state = 'ABANDONED',
                    lease_expires_at = NULL,
                    updated_at = GREATEST(updated_at, clock_timestamp())
                WHERE id = ?
                  AND state IN ('STAGING', 'READY')
                  AND claim_token = ?
                """, attemptId, claimToken) == 1;
    }
    /**
     * Atomically fences an expired uploader or acquires an abandoned attempt.
     * Returns the new claim token, or null if another claim is active.
     */
    public Long claimForRecovery(UUID attemptId, Duration lease) {
        validateLease(lease);

        var tokens = jdbc.query("""
                UPDATE docgrid.upload_attempt
                SET state = 'RECLAIM_PENDING',
                    claim_token = claim_token + 1,
                    lease_expires_at =
                        clock_timestamp() + (? * interval '1 millisecond'),
                    cleanup_attempts = cleanup_attempts + 1,
                    updated_at = GREATEST(updated_at, clock_timestamp())
                WHERE id = ?
                  AND (
                      (state IN ('STAGING', 'READY')
                          AND lease_expires_at <= clock_timestamp())
                      OR state = 'ABANDONED'
                      OR (state = 'RECLAIM_PENDING'
                          AND lease_expires_at <= clock_timestamp())
                  )
                  AND cleanup_attempts < 5
                  AND claim_token < 9223372036854775807
                  AND (
                      next_recovery_at IS NULL
                      OR next_recovery_at <= clock_timestamp()
                  )
                RETURNING claim_token
                """,
                (rs, rowNum) -> rs.getLong("claim_token"),
                lease.toMillis(), attemptId);

        return tokens.isEmpty() ? null : tokens.get(0);
    }

    public Long claimForRecovery(
            UUID attemptId, UUID objectId, String storageKey, Duration lease) {
        validateLease(lease);

        var tokens = jdbc.query("""
                UPDATE docgrid.upload_attempt
                SET state = 'RECLAIM_PENDING',
                    claim_token = claim_token + 1,
                    lease_expires_at =
                        clock_timestamp() + (? * interval '1 millisecond'),
                    cleanup_attempts = cleanup_attempts + 1,
                    updated_at = GREATEST(updated_at, clock_timestamp())
                WHERE id = ?
                  AND object_id = ?
                  AND storage_key = ?
                  AND (
                      (state IN ('STAGING', 'READY')
                          AND lease_expires_at <= clock_timestamp())
                      OR state = 'ABANDONED'
                      OR (state = 'RECLAIM_PENDING'
                          AND lease_expires_at <= clock_timestamp())
                  )
                  AND cleanup_attempts < 5
                  AND claim_token < 9223372036854775807
                  AND (
                      next_recovery_at IS NULL
                      OR next_recovery_at <= clock_timestamp()
                  )
                RETURNING claim_token
                """,
                (rs, rowNum) -> rs.getLong("claim_token"),
                lease.toMillis(), attemptId, objectId, storageKey);

        return tokens.isEmpty() ? null : tokens.get(0);
    }
    /**
     * Finalizes cleanup only for the recovery worker holding the current claim.
     * The caller must verify filesystem absence before invoking this method.
     */
    /**
     * Defers a recovery attempt only while the supplied claim remains active.
     * A stale worker cannot reschedule a newer worker's claim.
     */
    public enum RecoveryFailureOutcome {
        RETRY_SCHEDULED,
        TERMINALIZED,
        STALE_CLAIM
    }

    /**
     * Atomically schedules bounded exponential backoff or terminalizes
     * the fifth failed cleanup attempt.
     *
     * The claim token and active lease fence stale workers.
     */
    public RecoveryFailureOutcome recordRecoveryIoFailure(
            UUID attemptId, long claimToken) {

        var outcomes = jdbc.query("""
                UPDATE docgrid.upload_attempt
                SET state = CASE
                        WHEN cleanup_attempts >= 5
                            THEN 'RECOVERY_FAILED'
                        ELSE 'RECLAIM_PENDING'
                    END,
                    recovery_failure_reason = CASE
                        WHEN cleanup_attempts >= 5
                            THEN 'IO_RETRY_EXHAUSTED'
                        ELSE NULL
                    END,
                    next_recovery_at = CASE
                        WHEN cleanup_attempts >= 5 THEN NULL
                        ELSE clock_timestamp()
                            + (
                                (1 << (cleanup_attempts - 1))
                                * interval '1 minute'
                              )
                    END,
                    lease_expires_at = CASE
                        WHEN cleanup_attempts >= 5 THEN NULL
                        ELSE clock_timestamp()
                    END,
                    updated_at = GREATEST(updated_at, clock_timestamp())
                WHERE id = ?
                  AND state = 'RECLAIM_PENDING'
                  AND claim_token = ?
                  AND lease_expires_at > clock_timestamp()
                  AND cleanup_attempts BETWEEN 1 AND 5
                RETURNING state
                """,
                (rs, rowNum) -> rs.getString("state"),
                attemptId, claimToken);

        if (outcomes.isEmpty()) {
            return RecoveryFailureOutcome.STALE_CLAIM;
        }

        return "RECOVERY_FAILED".equals(outcomes.get(0))
                ? RecoveryFailureOutcome.TERMINALIZED
                : RecoveryFailureOutcome.RETRY_SCHEDULED;
    }
    public boolean scheduleRecoveryRetry(
            UUID attemptId, long claimToken, Duration delay) {
        if (delay == null || delay.isNegative() || delay.isZero()) {
            throw new IllegalArgumentException("Retry delay must be positive");
        }

        return jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET next_recovery_at =
                        clock_timestamp() + (? * interval '1 millisecond'),
                    lease_expires_at = clock_timestamp(),
                    updated_at = GREATEST(updated_at, clock_timestamp())
                WHERE id = ?
                  AND state = 'RECLAIM_PENDING'
                  AND claim_token = ?
                  AND lease_expires_at > clock_timestamp()
                """, delay.toMillis(), attemptId, claimToken) == 1;
    }
    /**
     * Terminally quarantines an attempt held by the current recovery claimant.
     * Does not delete or modify the original file.
     */
    /**
     * Terminalizes an expired fifth recovery claim.
     * Does not acquire a new claim or access the filesystem.
     */
    public boolean reconcileExpiredExhaustedClaim(UUID attemptId) {
        return jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET state = 'RECOVERY_FAILED',
                    recovery_failure_reason = 'RECOVERY_LEASE_EXHAUSTED',
                    lease_expires_at = NULL,
                    next_recovery_at = NULL,
                    updated_at = GREATEST(updated_at, clock_timestamp())
                WHERE id = ?
                  AND state = 'RECLAIM_PENDING'
                  AND cleanup_attempts >= 5
                  AND lease_expires_at <= clock_timestamp()
                """, attemptId) == 1;
    }
    public boolean markRecoveryFailed(
            UUID attemptId, long claimToken, String reason) {
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException(
                    "Recovery failure reason must not be blank");
        }

        return jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET state = 'RECOVERY_FAILED',
                    recovery_failure_reason = ?,
                    lease_expires_at = NULL,
                    next_recovery_at = NULL,
                    updated_at = GREATEST(updated_at, clock_timestamp())
                WHERE id = ?
                  AND state = 'RECLAIM_PENDING'
                  AND claim_token = ?
                  AND lease_expires_at > clock_timestamp()
                """, reason, attemptId, claimToken) == 1;
    }
    public boolean markReclaimed(UUID attemptId, long claimToken) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "Recovery finalization requires an active transaction");
        }

        return jdbc.update("""
                UPDATE docgrid.upload_attempt
                SET state = 'RECLAIMED',
                    lease_expires_at = NULL,
                    next_recovery_at = NULL,
                    updated_at = GREATEST(updated_at, clock_timestamp())
                WHERE id = ?
                  AND state = 'RECLAIM_PENDING'
                  AND claim_token = ?
                  AND lease_expires_at > clock_timestamp()
                """, attemptId, claimToken) == 1;
    }
    /**
     * Locks a current recovery claim until the caller's transaction completes.
     * The caller must acquire the object filesystem lock before this DB lock.
     */
    public boolean lockActiveRecoveryClaim(
            UUID attemptId, UUID objectId, String storageKey, long claimToken) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "Recovery fencing requires an active transaction");
        }

        var tokens = jdbc.query("""
                SELECT claim_token
                FROM docgrid.upload_attempt
                WHERE id = ?
                  AND object_id = ?
                  AND storage_key = ?
                  AND state = 'RECLAIM_PENDING'
                  AND claim_token = ?
                  AND lease_expires_at > clock_timestamp()
                FOR UPDATE
                """,
                (rs, rowNum) -> rs.getLong("claim_token"),
                attemptId, objectId, storageKey, claimToken);

        return tokens.size() == 1;
    }
    /**
     * Defense-in-depth check before deleting an unpublished original.
     * Must be called after locking the recovery attempt row in the same transaction.
     */
    public boolean hasPersistedObject(UUID objectId, String storageKey) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "Metadata recovery guard requires an active transaction");
        }

        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1
                    FROM docgrid.stored_object
                    WHERE id = ? OR storage_key = ?
                )
                """, Boolean.class, objectId, storageKey));
    }
    public record RecoveryCandidate(UUID attemptId, UUID objectId, String storageKey) {}

    /**
     * Read-only discovery. A candidate must still acquire the recovery claim
     * before any filesystem operation. Does not reserve or mutate attempts.
     */
    public java.util.List<RecoveryCandidate> findRecoveryCandidates(int limit) {
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("Recovery batch limit must be between 1 and 100");
        }

        return jdbc.query("""
                SELECT id, object_id, storage_key
                FROM docgrid.upload_attempt
                WHERE (
                    (state IN ('STAGING', 'READY')
                        AND lease_expires_at <= clock_timestamp())
                    OR state = 'ABANDONED'
                    OR (state = 'RECLAIM_PENDING'
                        AND lease_expires_at <= clock_timestamp())
                )
                  AND claim_token < 9223372036854775807
                  AND (
                      next_recovery_at IS NULL
                      OR next_recovery_at <= clock_timestamp()
                  )
                ORDER BY
                    CASE
                        WHEN state = 'ABANDONED' THEN updated_at
                        ELSE lease_expires_at
                    END,
                    id
                LIMIT ?
                """,
                (rs, rowNum) -> new RecoveryCandidate(
                        rs.getObject("id", UUID.class),
                        rs.getObject("object_id", UUID.class),
                        rs.getString("storage_key")),
                limit);
    }
    private static void validateLease(Duration lease) {
        if (lease == null || lease.isNegative() || lease.isZero()
                || lease.toMillis() < 1) {
            throw new IllegalArgumentException("Upload lease must be positive");
        }
    }
}