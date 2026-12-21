package com.codeforgelabs.docgrid.document.application;

import com.codeforgelabs.docgrid.identity.LocalDocumentOwner;
import com.codeforgelabs.docgrid.storage.OriginalDocumentReader;
import com.codeforgelabs.docgrid.storage.OriginalContent;
import com.codeforgelabs.docgrid.processing.ProcessingFailure;
import com.codeforgelabs.docgrid.processing.ProcessingFailure.Code;
import java.io.IOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
public class DocumentReadService {
    private static final Logger log = LoggerFactory.getLogger(DocumentReadService.class);
    private static final String SELECT_CURRENT_VERSION = """
            SELECT d.id, d.title, d.created_at, v.id AS version_id, v.duplicate_detected_at_upload,
                o.id AS object_id, o.storage_key, o.sha256, o.size_bytes
            FROM docgrid.document d
            CROSS JOIN LATERAL (
                SELECT id, object_id, duplicate_detected_at_upload
                FROM docgrid.document_version
                WHERE document_id = d.id
                ORDER BY version_no DESC
                LIMIT 1
            ) v
            JOIN docgrid.stored_object o ON o.id = v.object_id
            WHERE d.workspace_id = ? AND d.owner_id = ?
            """;

    private final JdbcTemplate jdbc;
    private final OriginalDocumentReader storage;
    private final TransactionTemplate listTransaction;

    public DocumentReadService(JdbcTemplate jdbc, OriginalDocumentReader storage,
            PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.storage = storage;
        listTransaction = new TransactionTemplate(transactionManager);
        listTransaction.setReadOnly(true);
        listTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        listTransaction.setTimeout(5);
    }

    public DocumentPage list(String username, int page, int size) {
        LocalDocumentOwner owner = LocalDocumentOwner.fromUsername(username);
        long offset = (long) page * size;
        try {
            return listTransaction.execute(status -> {
                List<DocumentMetadata> items = jdbc.query(SELECT_CURRENT_VERSION + """
                        ORDER BY d.created_at DESC, d.id DESC
                        LIMIT ? OFFSET ?
                        """, (row, index) -> metadata(row), owner.workspaceId(), owner.ownerId(), size, offset);
                Long total = jdbc.queryForObject("""
                        SELECT count(*) FROM docgrid.document d
                        WHERE d.workspace_id = ? AND d.owner_id = ?
                            AND EXISTS (SELECT 1 FROM docgrid.document_version v WHERE v.document_id = d.id)
                        """, Long.class, owner.workspaceId(), owner.ownerId());
                return new DocumentPage(items, page, size, total);
            });
        } catch (DataAccessException | TransactionException failure) {
            throw databaseUnavailable(failure);
        }
    }

    public DocumentMetadata get(String username, UUID documentId) {
        return findOwnedVersion(username, documentId).metadata();
    }

    public Download download(String username, UUID documentId) {
        OwnedVersion version = findOwnedVersion(username, documentId);
        long size = version.metadata().sizeBytes();
        try {
            return new Download(storage.original(version.objectId(), version.storageKey(), size), size, version.metadata().sha256());
        } catch (IOException failure) {
            log.warn("Private original unavailable for object {}", version.objectId());
            throw storageUnavailable(failure);
        }
    }

    /**
     * Resolves the exact immutable version recorded at job submission.
     * All document identity and ownership dimensions must match.
     */
    public Download downloadVersion(
            UUID documentId,
            UUID versionId,
            UUID workspaceId,
            UUID ownerId) {

        OwnedVersion version;

        try {
            version = jdbc.query("""
                    SELECT d.id,
                           d.title,
                           d.created_at,
                           v.id AS version_id,
                           v.duplicate_detected_at_upload,
                           o.id AS object_id,
                           o.storage_key,
                           o.sha256,
                           o.size_bytes
                    FROM docgrid.document d
                    JOIN docgrid.document_version v
                        ON v.document_id = d.id
                    JOIN docgrid.stored_object o
                        ON o.id = v.object_id
                    WHERE d.id = ?
                      AND v.id = ?
                      AND d.workspace_id = ?
                      AND d.owner_id = ?
                    """,
                    (row, index) -> new OwnedVersion(
                            metadata(row),
                            row.getObject("object_id", UUID.class),
                            row.getString("storage_key")),
                    documentId,
                    versionId,
                    workspaceId,
                    ownerId)
                    .stream()
                    .findFirst()
                    .orElseThrow(() -> new ProcessingFailure(
                            Code.VERSION_NOT_FOUND,
                            "Document version not found"));

        } catch (DataAccessException failure) {
            throw databaseUnavailable(failure);
        }

        long size = version.metadata().sizeBytes();

        try {
            return new Download(
                    storage.original(
                            version.objectId(),
                            version.storageKey(),
                            size),
                    size,
                    version.metadata().sha256());

        } catch (IOException failure) {
            log.warn(
                    "Private original unavailable for object {}",
                    version.objectId());

            throw storageUnavailable(failure);
        }
    }

    private OwnedVersion findOwnedVersion(String username, UUID documentId) {
        LocalDocumentOwner owner = LocalDocumentOwner.fromUsername(username);
        try {
            return jdbc.query(SELECT_CURRENT_VERSION + " AND d.id = ?",
                    (row, index) -> new OwnedVersion(metadata(row), row.getObject("object_id", UUID.class),
                            row.getString("storage_key")),
                    owner.workspaceId(), owner.ownerId(), documentId).stream().findFirst()
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Document not found"));
        } catch (DataAccessException failure) {
            throw databaseUnavailable(failure);
        }
    }

    private static DocumentMetadata metadata(ResultSet row) throws SQLException {
        return new DocumentMetadata(row.getObject("id", UUID.class), row.getObject("version_id", UUID.class),
                row.getString("title"), HexFormat.of().formatHex(row.getBytes("sha256")), row.getLong("size_bytes"),
                row.getObject("created_at", OffsetDateTime.class), row.getBoolean("duplicate_detected_at_upload"));
    }

    private static ProcessingFailure databaseUnavailable(RuntimeException cause) {
        return new ProcessingFailure(
                Code.DATABASE_UNAVAILABLE,
                "Document data is unavailable",
                cause);
    }

    private static ProcessingFailure storageUnavailable(IOException cause) {
        return new ProcessingFailure(
                Code.STORAGE_UNAVAILABLE,
                "Document data is unavailable",
                cause);
    }

    private record OwnedVersion(DocumentMetadata metadata, UUID objectId, String storageKey) {}

    public record DocumentPage(List<DocumentMetadata> items, int page, int size, long totalElements) {}

    public record Download(OriginalContent content, long size, String sha256) {}
}
