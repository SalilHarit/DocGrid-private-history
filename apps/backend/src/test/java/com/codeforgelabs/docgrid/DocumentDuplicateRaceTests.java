
package com.codeforgelabs.docgrid;

import static org.assertj.core.api.Assertions.*;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@ActiveProfiles("dev")
@Import(PostgreSqlMigrationTests.ContainerConfiguration.class)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    useMainMethod = SpringBootTest.UseMainMethod.ALWAYS,
    properties = {
        "DOCGRID_DB_RUNTIME_PASSWORD=test",
        "DOCGRID_DB_MIGRATION_PASSWORD=test",
        "DOCGRID_DEV_PASSWORD=local-upload-fixture",
        "spring.security.user.name=upload-fixture",
        "spring.security.user.password=local-upload-fixture",
        "DOCGRID_DEV_SECOND_USER=second-fixture",
        "DOCGRID_DEV_SECOND_PASSWORD=local-second-fixture",
        "spring.servlet.multipart.max-file-size=1MB",
        "spring.servlet.multipart.max-request-size=2MB"
    }
)
class DocumentDuplicateRaceTests {

    @Autowired
    DataSource dataSource;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void concurrentFirstUploadsCanBothPersistAsNonDuplicates()
            throws Exception {

        UUID workspace = UUID.randomUUID();
        byte[] digest = new byte[32];
        new SecureRandom().nextBytes(digest);

        CyclicBarrier bothReadsComplete = new CyclicBarrier(2);

        try (var executor = Executors.newFixedThreadPool(2)) {

            var first = executor.submit(() ->
                insertAfterCoordinatedLookup(
                    workspace, digest, bothReadsComplete));

            var second = executor.submit(() ->
                insertAfterCoordinatedLookup(
                    workspace, digest, bothReadsComplete));

            UUID firstId = first.get(15, TimeUnit.SECONDS);
            UUID secondId = second.get(15, TimeUnit.SECONDS);

            assertThat(firstId).isNotEqualTo(secondId);

            var flags = jdbc.queryForList("""
                SELECT v.duplicate_detected_at_upload
                FROM docgrid.document_version v
                WHERE v.document_id IN (?, ?)
                """, Boolean.class, firstId, secondId);

            assertThat(flags).hasSize(2);
            assertThat(flags).containsExactlyInAnyOrder(false, false);
        }
    }

    private UUID insertAfterCoordinatedLookup(
            UUID workspace,
            byte[] digest,
            CyclicBarrier barrier) throws Exception {

        UUID documentId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();

        try (Connection connection = dataSource.getConnection()) {

            connection.setAutoCommit(false);
            connection.setTransactionIsolation(
                Connection.TRANSACTION_READ_COMMITTED);

            try {
                boolean duplicate;

                try (PreparedStatement query =
                        connection.prepareStatement("""
                            SELECT EXISTS (
                                SELECT 1
                                FROM docgrid.stored_object o
                                JOIN docgrid.document_version v
                                  ON v.object_id = o.id
                                JOIN docgrid.document d
                                  ON d.id = v.document_id
                                WHERE o.sha256 = ?
                                  AND d.workspace_id = ?
                            )
                            """)) {

                    query.setBytes(1, digest);
                    query.setObject(2, workspace);

                    try (ResultSet result = query.executeQuery()) {
                        result.next();
                        duplicate = result.getBoolean(1);
                    }
                }

                // Neither transaction inserts until both have read.
                barrier.await(5, TimeUnit.SECONDS);

                Timestamp now = Timestamp.from(Instant.now());

                try (PreparedStatement insert =
                        connection.prepareStatement("""
                            INSERT INTO docgrid.stored_object
                              (id, storage_key, sha256,
                               size_bytes, created_at)
                            VALUES (?, ?, ?, ?, ?)
                            """)) {

                    insert.setObject(1, objectId);
                    insert.setString(
                        2, objectId + "/original.pdf");
                    insert.setBytes(3, digest);
                    insert.setLong(4, 1L);
                    insert.setTimestamp(5, now);
                    insert.executeUpdate();
                }

                try (PreparedStatement insert =
                        connection.prepareStatement("""
                            INSERT INTO docgrid.document
                              (id, workspace_id, owner_id,
                               title, created_at)
                            VALUES (?, ?, ?, ?, ?)
                            """)) {

                    insert.setObject(1, documentId);
                    insert.setObject(2, workspace);
                    insert.setObject(3, UUID.randomUUID());
                    insert.setString(4, "Race fixture");
                    insert.setTimestamp(5, now);
                    insert.executeUpdate();
                }

                try (PreparedStatement insert =
                        connection.prepareStatement("""
                            INSERT INTO docgrid.document_version
                              (id, document_id, version_no,
                               object_id, media_type,
                               duplicate_detected_at_upload)
                            VALUES (?, ?, 1, ?,
                                    'application/pdf', ?)
                            """)) {

                    insert.setObject(1, versionId);
                    insert.setObject(2, documentId);
                    insert.setObject(3, objectId);
                    insert.setBoolean(4, duplicate);
                    insert.executeUpdate();
                }

                connection.commit();
                return documentId;

            } catch (Exception failure) {
                connection.rollback();
                throw failure;
            }
        }
    }
}
