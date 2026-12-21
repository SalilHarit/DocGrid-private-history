package com.codeforgelabs.docgrid.job.infrastructure;

import com.codeforgelabs.docgrid.job.application.JobClaim;
import com.codeforgelabs.docgrid.job.application.JobCoordinationPort;
import com.codeforgelabs.docgrid.storage.PublishedResult;

import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Repository
@Profile("dev")
public class JobLifecycleRepository implements JobCoordinationPort {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public JobLifecycleRepository(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager) {

        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);

        transactions.setIsolationLevel(
                TransactionDefinition.ISOLATION_READ_COMMITTED);

        transactions.setPropagationBehavior(
                TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        transactions.setTimeout(10);
    }

    @Override
    public Optional<JobClaim> claimNext(String workerId) {
        return claimNext(workerId, Set.of(NATIVE_PROCESSOR));
    }

    @Override
    public Optional<JobClaim> claimNext(String workerId, Set<String> processors) {
        Set<String> supported = JobCoordinationPort.validateProcessors(processors);

        if (workerId == null || workerId.isBlank()) {
            throw new IllegalArgumentException("Worker ID is required");
        }

        UUID token = UUID.randomUUID();

        return transactions.execute(status -> {

            jdbc.execute("SET LOCAL lock_timeout = '3s'");

            var claims = jdbc.query("""
                    WITH candidate AS (
                        SELECT id
                        FROM docgrid.processing_job
                        WHERE state IN ('QUEUED', 'RETRY_WAIT')
                          AND ((? AND processor_version = 'native-pdf-v1')
                            OR (? AND processor_version = 'ocr-pdf-v1'))
                          AND next_run_at <= clock_timestamp()
                          AND attempt_count < max_attempts
                        ORDER BY next_run_at, id
                        LIMIT 1
                        FOR UPDATE SKIP LOCKED
                    )
                    UPDATE docgrid.processing_job AS job
                    SET state = 'RUNNING',
                        attempt_count = job.attempt_count + 1,
                        lease_token = ?,
                        lease_until = clock_timestamp()
                            + interval '60 seconds',
                        progress_done = 0,
                        progress_total = NULL,
                        error_code = NULL,
                        updated_at = GREATEST(updated_at, clock_timestamp())
                    FROM candidate
                    WHERE job.id = candidate.id
                    RETURNING job.id,
                              job.document_id,
                              job.version_id,
                              job.workspace_id,
                              job.owner_id,
                              job.type,
                              job.processor_version,
                              job.attempt_count,
                              job.lease_token,
                              job.lease_until
                    """,
                    (rs, rowNum) -> new JobClaim(
                            rs.getObject("id", UUID.class),
                            rs.getObject("document_id", UUID.class),
                            rs.getObject("version_id", UUID.class),
                            rs.getObject("workspace_id", UUID.class),
                            rs.getObject("owner_id", UUID.class),
                            rs.getString("type"),
                            rs.getString("processor_version"),
                            rs.getInt("attempt_count"),
                            rs.getObject("lease_token", UUID.class),
                            rs.getObject(
                                    "lease_until",
                                    OffsetDateTime.class)),
                    supported.contains(NATIVE_PROCESSOR),
                    supported.contains(OCR_PROCESSOR),
                    token);

            if (claims.isEmpty()) {
                return Optional.empty();
            }

            JobClaim claim = claims.getFirst();

            jdbc.update("""
                    INSERT INTO docgrid.job_attempt
                        (id, job_id, attempt_no, worker_id, started_at)
                    VALUES (?, ?, ?, ?, GREATEST(
                        clock_timestamp(),
                        (SELECT updated_at
                         FROM docgrid.processing_job
                         WHERE id = ?)
                    ))
                    """,
                    claim.leaseToken(),
                    claim.jobId(),
                    claim.attemptNumber(),
                    workerId,
                    claim.jobId());

            return Optional.of(claim);
        });
    }

    public boolean heartbeat(UUID jobId, UUID token) {

        return Boolean.TRUE.equals(
                transactions.execute(status -> {

                    jdbc.execute(
                            "SET LOCAL lock_timeout = '3s'");

                    var locked = lockJob(jobId);

                    if (locked.isEmpty()
                            || !ownsLiveLease(
                                    locked.get(), token, "RUNNING")) {
                        return false;
                    }

                    return jdbc.update("""
                            UPDATE docgrid.processing_job
                            SET lease_until = clock_timestamp()
                                    + interval '60 seconds',
                                updated_at = GREATEST(updated_at, clock_timestamp())
                            WHERE id = ?
                              AND state = 'RUNNING'
                              AND lease_token = ?
                              AND lease_until > clock_timestamp()
                            """,
                            jobId, token) == 1;
                }));
    }

    @Override
    public boolean complete(
            UUID jobId, UUID token, PublishedResult result) {

        if (result == null) {
            throw new IllegalArgumentException(
                    "Published result is required");
        }

        return Boolean.TRUE.equals(transactions.execute(status -> {

            configureTransaction();

            var job = lockJob(jobId);

            if (job.isEmpty()
                    || !ownsLiveLease(job.get(), token, "RUNNING")) {
                return false;
            }

            if (!PublishedResult.keyFor(jobId, token).equals(result.key())) {
                throw new IllegalArgumentException(
                        "Published result does not belong to this attempt");
            }

            int updated = jdbc.update("""
                    UPDATE docgrid.processing_job
                    SET state = 'SUCCEEDED',
                        result_key = ?,
                        result_sha256 = ?,
                        result_size_bytes = ?,
                        error_code = NULL,
                        lease_token = NULL,
                        lease_until = NULL,
                        updated_at = GREATEST(updated_at, clock_timestamp())
                    WHERE id = ?
                      AND state = 'RUNNING'
                      AND lease_token = ?
                      AND lease_until > clock_timestamp()
                    """, result.key(),
                    HexFormat.of().parseHex(result.sha256()),
                    result.sizeBytes(), jobId, token);

            if (updated == 0) {
                return false;
            }

            closeAttempt(job.get(), "SUCCEEDED");

            // The authoritative result and its event commit or roll back together.
            int events = jdbc.update("""
                    INSERT INTO docgrid.outbox_event
                        (event_id, aggregate_id, aggregate_version, type,
                         schema_version, producer, correlation_id, payload)
                    SELECT ?, id, 1, 'JobCompleted', 1, 'docgrid-job', id,
                        jsonb_build_object(
                            'jobId', id,
                            'documentId', document_id,
                            'versionId', version_id,
                            'workspaceId', workspace_id,
                            'processorVersion', processor_version,
                            'resultSha256', encode(result_sha256, 'hex'),
                            'resultSizeBytes', result_size_bytes)
                    FROM docgrid.processing_job
                    WHERE id = ? AND state = 'SUCCEEDED'
                    """, UUID.randomUUID(), jobId);
            if (events != 1) {
                throw new IllegalStateException("Job completion event not recorded");
            }

            return true;
        }));
    }

    public boolean fail(
            UUID jobId,
            UUID token,
            String errorCode,
            boolean retryable) {

        if (errorCode == null || errorCode.isBlank()) {
            throw new IllegalArgumentException(
                    "Error code is required");
        }

        return Boolean.TRUE.equals(transactions.execute(status -> {

            configureTransaction();

            var locked = lockJob(jobId);

            if (locked.isEmpty()
                    || !ownsLiveLease(
                            locked.get(), token, "RUNNING")) {
                return false;
            }

            var job = locked.get();

            boolean retry = retryable
                    && job.attemptCount() < job.maxAttempts();

            int updated = jdbc.update("""
                    UPDATE docgrid.processing_job
                    SET state = ?,
                        error_code = ?,
                        next_run_at = clock_timestamp()
                            + (? * interval '1 second'),
                        lease_token = NULL,
                        lease_until = NULL,
                        updated_at = GREATEST(updated_at, clock_timestamp())
                    WHERE id = ?
                      AND state = 'RUNNING'
                      AND lease_token = ?
                      AND lease_until > clock_timestamp()
                    """,
                    retry ? "RETRY_WAIT" : "FAILED",
                    errorCode,
                    retry ? retryDelay(job.attemptCount()) : 0,
                    jobId,
                    token);

            if (updated == 0) {
                return false;
            }

            closeAttempt(job, retry ? "RETRY" : "FAILED");

            return true;
        }));
    }

    public CancellationResult cancel(
            UUID jobId, UUID workspaceId, UUID ownerId) {

        return transactions.execute(status -> {

            configureTransaction();

            var jobs = jdbc.query("""
                    SELECT id, state, attempt_count,
                           max_attempts, lease_token
                    FROM docgrid.processing_job
                    WHERE id = ?
                      AND workspace_id = ?
                      AND owner_id = ?
                    FOR UPDATE
                    """, this::mapLockedJob,
                    jobId, workspaceId, ownerId);

            if (jobs.isEmpty()) {
                return CancellationResult.NOT_FOUND;
            }

            var job = jobs.getFirst();

            return switch (job.state()) {

                case "QUEUED", "RETRY_WAIT" -> {

                    jdbc.update("""
                            UPDATE docgrid.processing_job
                            SET state = 'CANCELLED',
                                error_code = NULL,
                                updated_at = GREATEST(updated_at, clock_timestamp())
                            WHERE id = ?
                            """, jobId);

                    yield CancellationResult.CANCELLED;
                }

                case "RUNNING" -> {

                    jdbc.update("""
                            UPDATE docgrid.processing_job
                            SET state = 'CANCEL_REQUESTED',
                                updated_at = GREATEST(updated_at, clock_timestamp())
                            WHERE id = ?
                            """, jobId);

                    yield CancellationResult.REQUESTED;
                }

                case "CANCEL_REQUESTED" ->
                        CancellationResult.REQUESTED;

                case "CANCELLED" ->
                        CancellationResult.CANCELLED;

                default -> CancellationResult.CONFLICT;
            };
        });
    }

    public boolean acknowledgeCancellation(
            UUID jobId, UUID token) {

        return Boolean.TRUE.equals(transactions.execute(status -> {

            configureTransaction();

            var locked = lockJob(jobId);

            if (locked.isEmpty()
                    || !ownsLiveLease(
                            locked.get(),
                            token,
                            "CANCEL_REQUESTED")) {
                return false;
            }

            int updated = jdbc.update("""
                    UPDATE docgrid.processing_job
                    SET state = 'CANCELLED',
                        error_code = NULL,
                        lease_token = NULL,
                        lease_until = NULL,
                        updated_at = GREATEST(updated_at, clock_timestamp())
                    WHERE id = ?
                      AND state = 'CANCEL_REQUESTED'
                      AND lease_token = ?
                      AND lease_until > clock_timestamp()
                    """, jobId, token);

            if (updated == 0) {
                return false;
            }

            closeAttempt(locked.get(), "CANCELLED");

            return true;
        }));
    }

    public boolean recoverExpired() {

        return Boolean.TRUE.equals(transactions.execute(status -> {

            configureTransaction();

            var jobs = jdbc.query("""
                    SELECT id, state, attempt_count,
                           max_attempts, lease_token
                    FROM docgrid.processing_job
                    WHERE state IN (
                        'RUNNING', 'CANCEL_REQUESTED')
                      AND lease_until <= clock_timestamp()
                    ORDER BY lease_until, id
                    LIMIT 1
                    FOR UPDATE SKIP LOCKED
                    """, this::mapLockedJob);

            if (jobs.isEmpty()) {
                return false;
            }

            var job = jobs.getFirst();

            boolean cancelled =
                    job.state().equals("CANCEL_REQUESTED");

            boolean retry = !cancelled
                    && job.attemptCount() < job.maxAttempts();

            String nextState = cancelled
                    ? "CANCELLED"
                    : retry ? "RETRY_WAIT" : "FAILED";

            int updated = jdbc.update("""
                    UPDATE docgrid.processing_job
                    SET state = ?,
                        error_code = ?,
                        next_run_at = clock_timestamp()
                            + (? * interval '1 second'),
                        lease_token = NULL,
                        lease_until = NULL,
                        updated_at = GREATEST(updated_at, clock_timestamp())
                    WHERE id = ?
                      AND lease_token = ?
                      AND lease_until <= clock_timestamp()
                    """,
                    nextState,
                    cancelled ? null : "LEASE_EXPIRED",
                    retry ? retryDelay(job.attemptCount()) : 0,
                    job.id(),
                    job.token());

            if (updated == 0) {
                return false;
            }

            closeAttempt(
                    job,
                    cancelled ? "CANCELLED" : "EXPIRED");

            return true;
        }));
    }

    private void configureTransaction() {
        jdbc.execute("SET LOCAL lock_timeout = '3s'");
    }

    private Optional<LockedJob> lockJob(UUID jobId) {

        return jdbc.query("""
                SELECT id, state, attempt_count,
                       max_attempts, lease_token
                FROM docgrid.processing_job
                WHERE id = ?
                FOR UPDATE
                """, this::mapLockedJob, jobId)
                .stream()
                .findFirst();
    }

    private LockedJob mapLockedJob(
            java.sql.ResultSet rs, int row)
            throws java.sql.SQLException {

        return new LockedJob(
                rs.getObject("id", UUID.class),
                rs.getString("state"),
                rs.getInt("attempt_count"),
                rs.getInt("max_attempts"),
                rs.getObject("lease_token", UUID.class));
    }

    private boolean ownsLiveLease(
            LockedJob job, UUID token, String expectedState) {

        if (token == null
                || !token.equals(job.token())
                || !expectedState.equals(job.state())) {
            return false;
        }

        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT lease_until > clock_timestamp()
                FROM docgrid.processing_job
                WHERE id = ?
                """, Boolean.class, job.id()));
    }

    private void closeAttempt(LockedJob job, String outcome) {

        int updated = jdbc.update("""
                UPDATE docgrid.job_attempt
                SET outcome = ?,
                    ended_at = GREATEST(started_at, clock_timestamp())
                WHERE id = ?
                  AND job_id = ?
                  AND attempt_no = ?
                  AND outcome = 'RUNNING'
                """,
                outcome,
                job.token(),
                job.id(),
                job.attemptCount());

        if (updated != 1) {
            throw new IllegalStateException(
                    "Active attempt history is inconsistent");
        }
    }

    private static long retryDelay(int attempt) {

        long base = Math.min(
                60L,
                1L << Math.min(6, Math.max(0, attempt - 1)));

        long jitter = java.util.concurrent.ThreadLocalRandom
                .current()
                .nextLong(base + 1);

        return Math.min(60L, base + jitter);
    }

    private record LockedJob(
            UUID id,
            String state,
            int attemptCount,
            int maxAttempts,
            UUID token) {
    }

    public enum CancellationResult {
        NOT_FOUND,
        REQUESTED,
        CANCELLED,
        CONFLICT
    }


}
