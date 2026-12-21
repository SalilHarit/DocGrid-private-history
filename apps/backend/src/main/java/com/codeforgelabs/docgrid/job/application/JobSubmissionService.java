package com.codeforgelabs.docgrid.job.application;

import com.codeforgelabs.docgrid.identity.LocalDocumentOwner;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.UUID;

import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
@Profile("dev")
public class JobSubmissionService {

    private static final String OPERATION = "SUBMIT_JOB";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public JobSubmissionService(
            JdbcTemplate jdbc,
            PlatformTransactionManager manager) {

        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(manager);

        transaction.setIsolationLevel(
                TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(10);
    }

    public JobStatus submit(
            String username, String key, UUID versionId, String type) {

        validate(key, versionId, type);
        String processorVersion = "OCR_TEXT".equals(type)
                ? JobCoordinationPort.OCR_PROCESSOR
                : JobCoordinationPort.NATIVE_PROCESSOR;

        var owner = LocalDocumentOwner.fromUsername(username);
        byte[] hash = requestHash(versionId, type);

        String lockIdentity = "docgrid:job-submit:"
                + owner.workspaceId() + ":"
                + owner.ownerId() + ":"
                + OPERATION + ":" + key;

        try {
            return transaction.execute(status -> {

                jdbc.execute("SET LOCAL lock_timeout = '3s'");

                jdbc.query("""
                        SELECT pg_advisory_xact_lock(
                            hashtextextended(?, 0)
                        )
                        """,
                        (row, index) -> Boolean.TRUE,
                        lockIdentity);

                var existing = jdbc.query("""
                        SELECT job_id, request_hash
                        FROM docgrid.idempotency_record
                        WHERE workspace_id = ?
                          AND actor_id = ?
                          AND operation = ?
                          AND key = ?
                        """,
                        (row, index) -> new ExistingRequest(
                                row.getObject("job_id", UUID.class),
                                row.getBytes("request_hash")),
                        owner.workspaceId(),
                        owner.ownerId(),
                        OPERATION,
                        key);

                if (!existing.isEmpty()) {
                    var previous = existing.getFirst();

                    if (!MessageDigest.isEqual(
                            previous.hash(), hash)) {

                        throw new ResponseStatusException(
                                HttpStatus.CONFLICT,
                                "Idempotency key already used for a different request");
                    }

                    return findOwned(owner, previous.jobId());
                }

                UUID documentId = jdbc.query("""
                        SELECT d.id
                        FROM docgrid.document_version v
                        JOIN docgrid.document d
                          ON d.id = v.document_id
                        WHERE v.id = ?
                          AND d.workspace_id = ?
                          AND d.owner_id = ?
                        """,
                        (row, index) ->
                                row.getObject("id", UUID.class),
                        versionId,
                        owner.workspaceId(),
                        owner.ownerId())
                        .stream()
                        .findFirst()
                        .orElseThrow(JobSubmissionService::notFound);

                UUID jobId = UUID.randomUUID();

                jdbc.update("""
                        INSERT INTO docgrid.processing_job
                            (id, document_id, version_id,
                             workspace_id, owner_id,
                             type, processor_version)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        """,
                        jobId, documentId, versionId,
                        owner.workspaceId(), owner.ownerId(),
                        type, processorVersion);

                jdbc.update("""
                        INSERT INTO docgrid.idempotency_record
                            (workspace_id, actor_id, operation,
                             key, request_hash, job_id)
                        VALUES (?, ?, ?, ?, ?, ?)
                        """,
                        owner.workspaceId(), owner.ownerId(),
                        OPERATION, key, hash, jobId);

                return findOwned(owner, jobId);
            });

        } catch (DataAccessException | TransactionException failure) {
            throw unavailable();
        }
    }

    public JobStatus get(String username, UUID jobId) {
        try {
            return findOwned(
                    LocalDocumentOwner.fromUsername(username),
                    jobId);
        } catch (DataAccessException failure) {
            throw unavailable();
        }
    }

    private JobStatus findOwned(
            LocalDocumentOwner owner, UUID jobId) {

        return jdbc.query("""
                SELECT id, version_id, type, processor_version,
                       state, attempt_count, max_attempts,
                       progress_done, progress_total, error_code,
                       created_at, updated_at
                FROM docgrid.processing_job
                WHERE id = ?
                  AND workspace_id = ?
                  AND owner_id = ?
                """,
                (row, index) -> map(row),
                jobId, owner.workspaceId(), owner.ownerId())
                .stream()
                .findFirst()
                .orElseThrow(JobSubmissionService::notFound);
    }

    private static JobStatus map(ResultSet row)
            throws SQLException {

        return new JobStatus(
                row.getObject("id", UUID.class),
                row.getObject("version_id", UUID.class),
                row.getString("type"),
                row.getString("processor_version"),
                row.getString("state"),
                row.getInt("attempt_count"),
                row.getInt("max_attempts"),
                row.getLong("progress_done"),
                row.getObject("progress_total", Long.class),
                row.getString("error_code"),
                row.getObject("created_at", OffsetDateTime.class),
                row.getObject("updated_at", OffsetDateTime.class));
    }

    private static void validate(
            String key, UUID versionId, String type) {

        if (key == null || !key.matches("[!-~]{1,128}")) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Idempotency-Key must contain 1-128 visible ASCII characters");
        }

        if (versionId == null || (!"EXTRACT_TEXT".equals(type)
                && !"OCR_TEXT".equals(type))) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Supply a versionId and supported job type");
        }
    }

    private static byte[] requestHash(UUID versionId, String type) {
        try {
            String canonical = "submit-job:v1\n"
                    + versionId + "\n" + type;

            return MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8));

        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(
                    "SHA-256 unavailable", impossible);
        }
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(
                HttpStatus.NOT_FOUND, "Resource not found");
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE,
                "Job submission or lookup unavailable");
    }

    private record ExistingRequest(UUID jobId, byte[] hash) {}

    public record JobStatus(
            UUID id,
            UUID versionId,
            String type,
            String processorVersion,
            String state,
            int attemptCount,
            int maxAttempts,
            long progressDone,
            Long progressTotal,
            String errorCode,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt) {}
}
