package com.codeforgelabs.docgrid.document.application;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.Semaphore;

import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.io.RandomAccessReadBufferedFile;
import org.apache.pdfbox.pdfparser.PDFParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import com.codeforgelabs.docgrid.document.persistence.UploadAttemptRepository;
import com.codeforgelabs.docgrid.identity.LocalDocumentOwner;
import com.codeforgelabs.docgrid.storage.ObjectFileLock;
import com.codeforgelabs.docgrid.storage.UploadStagingStorage;
import com.codeforgelabs.docgrid.storage.StagedUpload;

@Service
@Profile("dev")
public class DocumentUploadService {
    private static final Logger log = LoggerFactory.getLogger(DocumentUploadService.class);
    private static final byte[] PDF_HEADER = "%PDF-".getBytes(StandardCharsets.US_ASCII);

    private static final Duration UPLOAD_LEASE = Duration.ofMinutes(5);
    private final UploadAttemptRepository attempts;
    private final UploadRecoveryCoordinator recovery;
    private final ObjectFileLock objectFileLock;
    private final TransactionTemplate promotionTransaction;
    private final UploadStagingStorage storage;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final Semaphore pdfValidationSlots = new Semaphore(2);

    public DocumentUploadService(
            UploadStagingStorage storage,
            UploadAttemptRepository attempts,
            UploadRecoveryCoordinator recovery,
            ObjectFileLock objectFileLock,
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager) {
        this.storage = storage;
        this.attempts = attempts;
        this.recovery = recovery;
        this.objectFileLock = objectFileLock;
        this.promotionTransaction = new TransactionTemplate(transactionManager);
        promotionTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        promotionTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        promotionTransaction.setTimeout(30);
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
        transaction.setPropagationBehavior(
                TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(
                TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(5);
    }

    private void acquireDuplicateClassificationLock(
            UUID workspaceId, byte[] digest) {

        String lockIdentity = workspaceId + ":" + HexFormat.of().formatHex(digest);

        jdbc.execute((ConnectionCallback<Void>) connection -> {
            try (var timeout = connection.prepareStatement("""
                    SELECT set_config('lock_timeout', '3000ms', true)
                    """)) {
                timeout.execute();
            }

            try (var statement = connection.prepareStatement("""
                    SELECT pg_advisory_xact_lock(
                        hashtextextended(?, 0)
                    )
                    """)) {
                statement.setString(1, lockIdentity);
                statement.execute();
            }

            return null;
        });
    }

    public DocumentMetadata upload(
            InputStream input, long maxBytes,
            String originalFilename, String username) {

        String title = titleFrom(originalFilename);
        LocalDocumentOwner owner = LocalDocumentOwner.fromUsername(username);

        UUID objectId = UUID.randomUUID();
        UUID attemptId = UUID.randomUUID();
        String expectedKey = objectId + "/original.pdf";

        // No staging bytes may exist before durable registration.
        try {
            storage.prepareNewObject(objectId);

            attempts.create(
                    attemptId, objectId, expectedKey, UPLOAD_LEASE);

        } catch (IOException | DataAccessException | TransactionException failure) {
            log.warn("Unable to register upload attempt {}", attemptId);
            throw unavailable();
        }

        PreparedUpload prepared;
        String key;

        try (var ignored = objectFileLock.acquire(objectId)) {

            // Short transaction: prevent a delayed uploader from
            // creating staging bytes after recovery acquired ownership.
            boolean active = Boolean.TRUE.equals(
                    promotionTransaction.execute(status ->
                            attempts.lockActiveStagingClaim(
                                    attemptId, objectId, expectedKey, 1)));

            if (!active) {
                throw new UploadClaimLost(
                        "Staging claim is no longer active");
            }

            // The OS file lock covers staging, validation and promotion,
            // but no database transaction spans these operations.
            try (StagedUpload staged =
                    storage.stage(input, maxBytes, objectId)) {

                validatePdf(staged);

                key = promoteWithClaim(
                        staged, attemptId, objectId, expectedKey);

                prepared = new PreparedUpload(staged.size(), staged.digest().clone());
            }

        } catch (UploadClaimLost failure) {

            log.warn("Upload staging or promotion claim lost for {}",
                    objectId);

            throw unavailable();

        } catch (ResponseStatusException failure) {

            // Preserve the original validation response. Cleanup is
            // recoverable if closing the staged file was unsuccessful.
            tryAbandon(attemptId);
            throw failure;

        } catch (IOException failure) {

            tryAbandon(attemptId);
            throw unavailable();

        } catch (DataAccessException | TransactionException failure) {

            // Unexpected database outcome: preserve artifacts for
            // authoritative reconciliation rather than delete blindly.
            log.warn("Upload preparation needs reconciliation for {}",
                    objectId);

            throw unavailable();
        }

        // Release the object lock before publication. The publication
        // failure handler may invoke recovery and acquire it again.
        return writeMetadata(
                prepared, attemptId, objectId, key, title, owner);
    }

    /**
     * Caller holds the object lock across staging and promotion.
     */
    private String promoteWithClaim(
            StagedUpload staged, UUID attemptId,
            UUID objectId, String expectedKey)
            throws IOException {

        try {
            return promotionTransaction.execute(status -> {

                if (!attempts.lockActiveStagingClaim(
                        attemptId, objectId, expectedKey, 1)) {

                    throw new UploadClaimLost(
                            "Promotion claim is no longer active");
                }

                String key;

                try {
                    key = storage.promote(staged, objectId, attemptId);
                } catch (IOException failure) {
                    throw new PromotionIoFailure(failure);
                }

                if (!expectedKey.equals(key)
                        || !attempts.markReady(attemptId, 1)) {

                    throw new UploadClaimLost(
                            "Promotion could not transition to READY");
                }

                return key;
            });

        } catch (PromotionIoFailure failure) {
            throw failure.ioFailure;
        }
    }

    private boolean tryAbandon(UUID attemptId) {
        try {
            return attempts.abandon(attemptId, 1);
        } catch (DataAccessException failure) {
            log.warn("Unable to record abandonment for attempt {}", attemptId, failure);
            return false;
        }
    }

    private void validatePdf(StagedUpload staged) throws IOException {
        if (staged.size() == 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "PDF file is empty");
        }
        try (var input = Files.newInputStream(staged.path())) {
            if (!Arrays.equals(input.readNBytes(PDF_HEADER.length), PDF_HEADER)) {
                throw new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "File is not a PDF");
            }
        }
        if (!pdfValidationSlots.tryAcquire()) {
            throw unavailable();
        }
        try (var source = new RandomAccessReadBufferedFile(staged.path())) {
            var parser = new PDFParser(source, "", null, null, IOUtils.createTempFileOnlyStreamCache());
            try (var document = parser.parse(false)) {
                if (document.isEncrypted() || document.getNumberOfPages() < 1) {
                    throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT,
                            "PDF must be readable and contain at least one page");
                }
            }
        } catch (IOException failure) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "PDF is malformed or encrypted");
        } finally {
            pdfValidationSlots.release();
        }
    }

    private DocumentMetadata writeMetadata(PreparedUpload prepared, UUID attemptId, UUID objectId, String storageKey, String title,
            LocalDocumentOwner owner) {
        UUID documentId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        OffsetDateTime createdAt = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);

        try {
            return transaction.execute(status -> {
                try {
                    if (!attempts.publish(attemptId, objectId, storageKey, 1)) {
                        throw new UploadClaimLost("Upload attempt is no longer publishable");
                    }
                    acquireDuplicateClassificationLock(
                            owner.workspaceId(), prepared.digest());

                    boolean duplicate = Boolean.TRUE.equals(
                            jdbc.queryForObject("""
                                    SELECT EXISTS (
                                        SELECT 1
                                        FROM docgrid.stored_object o
                                        JOIN docgrid.document_version v ON v.object_id = o.id
                                        JOIN docgrid.document d ON d.id = v.document_id
                                        WHERE o.sha256 = ? AND d.workspace_id = ?
                                    )
                                    """, Boolean.class, prepared.digest(), owner.workspaceId()));
                    jdbc.update("""
                            INSERT INTO docgrid.stored_object (id, storage_key, sha256, size_bytes, created_at)
                            VALUES (?, ?, ?, ?, ?)
                            """, objectId, storageKey, prepared.digest(), prepared.size(), createdAt);
                    jdbc.update("""
                            INSERT INTO docgrid.document (id, workspace_id, owner_id, title, created_at)
                            VALUES (?, ?, ?, ?, ?)
                            """, documentId, owner.workspaceId(), owner.ownerId(), title, createdAt);
                    jdbc.update("""
                            INSERT INTO docgrid.document_version
                                (id, document_id, version_no, object_id, media_type, duplicate_detected_at_upload)
                            VALUES (?, ?, 1, ?, 'application/pdf', ?)
                            """, versionId, documentId, objectId, duplicate);
                    return new DocumentMetadata(documentId, versionId, title, HexFormat.of().formatHex(prepared.digest()),
                            prepared.size(), createdAt, duplicate);
                } catch (DataAccessException failure) {
                    throw new MetadataWriteFailure(failure);
                }
            });
        } catch (UploadClaimLost failure) {
            log.warn("Upload publication claim lost for object {}", objectId);
            throw unavailable();
        } catch (MetadataWriteFailure | CannotCreateTransactionException failure) {
            // The transaction either rolled back successfully or could not begin.
            if (tryAbandon(attemptId)) {
                if (!recovery.recover(attemptId, objectId, storageKey)) {
                    log.warn("Immediate recovery did not complete for object {}", objectId);
                }
            } else {
                log.warn("Upload abandonment not confirmed for object {}", objectId);
            }
            throw unavailable();
        } catch (DataAccessException | TransactionException failure) {
            // A failed commit acknowledgement can leave a committed row. Preserve the file
            // for reconciliation.
            log.warn("Upload transaction needs reconciliation for object {}", objectId);
            throw unavailable();
        }
    }

    private static String titleFrom(String originalFilename) {
        if (originalFilename == null) {
            return "Untitled PDF";
        }
        String filename = originalFilename.replace('\\', '/');
        String title = filename.substring(filename.lastIndexOf('/') + 1).replaceAll("\\p{Cntrl}", "").strip();
        return title.isEmpty() ? "Untitled PDF" : title;
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Upload could not complete");
    }

    private record PreparedUpload(long size, byte[] digest) {
    }

    private static final class PromotionIoFailure extends RuntimeException {
        private final IOException ioFailure;

        PromotionIoFailure(IOException cause) {
            super(cause);
            this.ioFailure = cause;
        }
    }
    private static final class UploadClaimLost extends RuntimeException {
        UploadClaimLost(String message) {
            super(message);
        }
    }

    private static final class MetadataWriteFailure extends RuntimeException {
        MetadataWriteFailure(DataAccessException cause) {
            super(cause);
        }
    }
}
