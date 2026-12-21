package com.codeforgelabs.docgrid;

import static org.assertj.core.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.codeforgelabs.docgrid.identity.LocalDocumentOwner;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@ActiveProfiles("dev")
@Import(PostgreSqlMigrationTests.ContainerConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, useMainMethod = SpringBootTest.UseMainMethod.ALWAYS, properties = {
        "DOCGRID_DB_RUNTIME_PASSWORD=test",
        "DOCGRID_DB_MIGRATION_PASSWORD=test",
        "spring.security.user.name=upload-fixture",
        "spring.security.user.password=local-upload-fixture",
        "DOCGRID_DEV_SECOND_USER=second-fixture",
        "DOCGRID_DEV_SECOND_PASSWORD=local-second-fixture",
        "spring.servlet.multipart.max-file-size=1MB",
        "spring.servlet.multipart.max-request-size=2MB",
        "docgrid.extraction.max-text-bytes=128"
})
class DocumentUploadTests {
    private static final String BASIC = "Basic " + Base64.getEncoder().encodeToString(
            "upload-fixture:local-upload-fixture".getBytes(StandardCharsets.UTF_8));
    private static final String SECOND_BASIC = "Basic " + Base64.getEncoder().encodeToString(
            "second-fixture:local-second-fixture".getBytes(StandardCharsets.UTF_8));

    @TempDir
    static Path temp;

    @DynamicPropertySource
    static void storageDirectory(DynamicPropertyRegistry properties) {
        properties.add("docgrid.storage.root", () -> root().toString());
    }

    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    com.codeforgelabs.docgrid.document.persistence.UploadAttemptRepository uploadAttempts;

    private final int port;
    private final JdbcTemplate jdbc;
    private final DataSource dataSource;
    private final JsonMapper json = new JsonMapper();

    @Autowired
    DocumentUploadTests(
            @LocalServerPort int port,
            JdbcTemplate jdbc,
            DataSource dataSource) {
        this.port = port;
        this.jdbc = jdbc;
        this.dataSource = dataSource;
    }

    @Test
    void savesExactOriginalAndReportsAnExistingWorkspaceMatch() throws Exception {
        byte[] pdf = pdf();
        try (var client = client()) {
            JsonNode token = csrf(client);
            var first = post(client, "report.pdf", pdf, BASIC, token);
            var second = post(client, "copy.pdf", pdf, BASIC, token);

            assertThat(first.statusCode()).as(first.body()).isEqualTo(201);
            assertThat(second.statusCode()).as(second.body()).isEqualTo(201);
            JsonNode document = json.readTree(first.body());
            JsonNode copy = json.readTree(second.body());
            UUID id = UUID.fromString(document.path("id").asString());
            assertThat(first.headers().firstValue("Location")).contains("/api/v1/documents/" + id);
            assertThat(document.path("sha256").asString())
                    .isEqualTo(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(pdf)));
            assertThat(document.path("sizeBytes").asLong()).isEqualTo(pdf.length);
            assertThat(document.path("duplicateDetected").asBoolean()).isFalse();
            assertThat(copy.path("duplicateDetected").asBoolean()).isTrue();
            assertThat(copy.path("id").asString()).isNotEqualTo(id.toString());
            assertThat(copy.path("sha256").asString()).isEqualTo(document.path("sha256").asString());

            String key = storageKey(id);
            assertThat(storageKey(UUID.fromString(copy.path("id").asString()))).isNotEqualTo(key);
            assertThat(key).matches("[0-9a-f-]{36}/original\\.pdf");
            assertThat(Files.readAllBytes(root().resolve(key))).isEqualTo(pdf);
        }
    }

    @Test
    void concurrentIdenticalUploadsPreserveDuplicateClassification()
            throws Exception {

        byte[] bytes = pdf();

        try (var firstClient = client();
                var secondClient = client();
                var executor = Executors.newFixedThreadPool(2)) {

            JsonNode firstCsrf = csrf(firstClient);
            JsonNode secondCsrf = csrf(secondClient);

            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);

            var first = executor.submit(() -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Start barrier timed out");
                }
                return post(firstClient, "concurrent-a.pdf",
                        bytes, BASIC, firstCsrf);
            });

            var second = executor.submit(() -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Start barrier timed out");
                }
                return post(secondClient, "concurrent-b.pdf",
                        bytes, BASIC, secondCsrf);
            });

            try {
                assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            } finally {
                start.countDown();
            }

            var firstResponse = first.get(20, TimeUnit.SECONDS);
            var secondResponse = second.get(20, TimeUnit.SECONDS);

            assertThat(firstResponse.statusCode())
                    .as(firstResponse.body()).isEqualTo(201);
            assertThat(secondResponse.statusCode())
                    .as(secondResponse.body()).isEqualTo(201);

            JsonNode firstDocument = json.readTree(firstResponse.body());
            JsonNode secondDocument = json.readTree(secondResponse.body());

            assertThat(firstDocument.path("id").asString())
                    .isNotEqualTo(secondDocument.path("id").asString());

            assertThat(firstDocument.path("sha256").asString())
                    .isEqualTo(secondDocument.path("sha256").asString());

            long duplicateCount = (firstDocument.path("duplicateDetected").asBoolean() ? 1 : 0)
                    + (secondDocument.path("duplicateDetected").asBoolean() ? 1 : 0);
            long persistedDuplicates = jdbc.queryForObject("""
                    SELECT count(*)
                    FROM docgrid.document_version
                    WHERE document_id IN (?, ?)
                      AND duplicate_detected_at_upload = true
                    """,
                    Long.class,
                    UUID.fromString(firstDocument.path("id").asString()),
                    UUID.fromString(secondDocument.path("id").asString()));

            assertThat(persistedDuplicates)
                    .as("Persisted duplicate classifications")
                    .isEqualTo(duplicateCount);
            assertThat(duplicateCount)
                    .as("Exactly one of two first-time uploads should be classified as a duplicate")
                    .isEqualTo(1);
        }
    }

    @Test
    void advisoryLockTimeoutRollsBackAndAllowsRecovery() throws Exception {
        byte[] bytes = pdf();
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);

        UUID workspaceId = LocalDocumentOwner.fromUsername("upload-fixture").workspaceId();

        String lockIdentity = workspaceId + ":" + HexFormat.of().formatHex(digest);

        long documentsBefore = documentCount();
        long objectsBefore = jdbc.queryForObject(
                "SELECT count(*) FROM docgrid.stored_object", Long.class);
        long filesBefore = fileCount();

        try (Connection blocker = dataSource.getConnection()) {
            blocker.setAutoCommit(false);

            try {
                // Hold the same advisory lock the upload service needs.
                try (var statement = blocker.prepareStatement("""
                        SELECT pg_advisory_xact_lock(
                            hashtextextended(?, 0)
                        )
                        """)) {
                    statement.setString(1, lockIdentity);
                    statement.execute();
                }

                try (var http = client()) {
                    JsonNode token = csrf(http);

                    long started = System.nanoTime();

                    var response = post(
                            http, "blocked.pdf", bytes, BASIC, token);

                    Duration elapsed = Duration.ofNanos(
                            System.nanoTime() - started);

                    assertThat(response.statusCode())
                            .as(response.body())
                            .isEqualTo(503);

                    assertThat(elapsed)
                            .as("Upload must terminate after database lock timeout")
                            .isGreaterThan(Duration.ofSeconds(2))
                            .isLessThan(Duration.ofSeconds(10));

                    assertThat(documentCount()).isEqualTo(documentsBefore);

                    assertThat(jdbc.queryForObject(
                            "SELECT count(*) FROM docgrid.stored_object",
                            Long.class)).isEqualTo(objectsBefore);

                    assertThat(fileCount()).isEqualTo(filesBefore);
                }
            } finally {
                // Rollback releases the transaction-scoped advisory lock.
                blocker.rollback();
            }
        }

        // A failed upload must not establish a duplicate.
        try (var http = client()) {
            JsonNode token = csrf(http);

            var retry = post(http, "retry.pdf", bytes, BASIC, token);

            assertThat(retry.statusCode())
                    .as(retry.body())
                    .isEqualTo(201);

            JsonNode document = json.readTree(retry.body());

            assertThat(document.path("duplicateDetected").asBoolean())
                    .isFalse();
        }
    }

    @Test
    void rejectsInvalidOrUnauthenticatedRequestsWithoutStoringAnything() throws Exception {
        long rows = documentCount();
        long files = fileCount();
        byte[] pdf = pdf();
        try (var client = client()) {
            JsonNode token = csrf(client);
            assertThat(post(client, "noauth.pdf", pdf, null, null).statusCode()).isEqualTo(401);
            assertThat(post(client, "no-csrf.pdf", pdf, BASIC, null).statusCode()).isEqualTo(403);
            assertThat(post(client, "wrong-type.pdf", "text".getBytes(StandardCharsets.US_ASCII), BASIC, token)
                    .statusCode()).isEqualTo(415);
            assertThat(post(client, "malformed.pdf", "%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII), BASIC, token)
                    .statusCode()).isEqualTo(422);
            assertThat(post(client, "large.pdf", new byte[1024 * 1024 + 1], BASIC, token)
                    .statusCode()).isEqualTo(413);
        }
        assertThat(documentCount()).isEqualTo(rows);
        assertThat(fileCount()).isEqualTo(files);
    }

    @Test
    void rollsBackMetadataAndRemovesThePromotedFileOnDatabaseFailure() throws Exception {
        long rows = documentCount();
        long objects = jdbc.queryForObject("SELECT count(*) FROM docgrid.stored_object", Long.class);
        long files = fileCount();
        var attemptIdsBefore = new java.util.HashSet<>(
                jdbc.queryForList(
                        "SELECT id FROM docgrid.upload_attempt",
                        java.util.UUID.class));
        jdbc.execute("""
                ALTER TABLE docgrid.document_version
                ADD CONSTRAINT reject_fixture_version CHECK (false) NOT VALID
                """);
        try (var client = client()) {
            assertThat(post(client, "database-failure.pdf", pdf(), BASIC, csrf(client)).statusCode()).isEqualTo(503);
        } finally {
            jdbc.execute("ALTER TABLE docgrid.document_version DROP CONSTRAINT reject_fixture_version");
        }
        assertThat(documentCount()).isEqualTo(rows);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM docgrid.stored_object", Long.class)).isEqualTo(objects);
        assertThat(fileCount()).isEqualTo(files);

        var newAttemptIds = jdbc.queryForList(
                "SELECT id FROM docgrid.upload_attempt",
                java.util.UUID.class);
        newAttemptIds.removeAll(attemptIdsBefore);

        assertThat(newAttemptIds).hasSize(1);

        var attemptId = newAttemptIds.get(0);
        assertThat(jdbc.queryForObject("""
                SELECT state
                FROM docgrid.upload_attempt
                WHERE id = ?
                """, String.class, attemptId))
                .isEqualTo("RECLAIMED");
    }

    @Test
    void rejectsUploadWhenPrivateStorageIsUnavailable() throws Exception {
        long rows = documentCount();
        Files.createDirectories(root());
        Path backup = Files.move(root(), temp.resolve("saved-storage"));
        try {
            Files.createFile(root());
            try (var client = client()) {
                assertThat(post(client, "storage-failure.pdf", pdf(), BASIC, csrf(client)).statusCode())
                        .isEqualTo(503);
            }
        } finally {
            Files.deleteIfExists(root());
            Files.move(backup, root());
        }
        assertThat(documentCount()).isEqualTo(rows);
    }

    @Test
    void scopesListingsDetailsAndOriginalsToTheAuthenticatedOwner() throws Exception {
        byte[] bytes = pdf();
        try (var alice = client(); var bob = client()) {
            long aliceTotal = list(alice, BASIC, "").path("totalElements").asLong();
            long bobTotal = list(bob, SECOND_BASIC, "").path("totalElements").asLong();
            JsonNode token = csrf(alice);
            JsonNode aliceFirst = upload(alice, bytes, BASIC, token);
            JsonNode aliceSecond = upload(alice, pdf(), BASIC, token);
            JsonNode bobCopy = upload(bob, bytes, SECOND_BASIC, csrf(bob, SECOND_BASIC));
            String first = aliceFirst.path("id").asString();
            String second = aliceSecond.path("id").asString();
            String copy = bobCopy.path("id").asString();
            jdbc.update("""
                    UPDATE docgrid.document SET created_at = TIMESTAMPTZ '2099-01-01 00:00:00Z' WHERE id IN (?, ?)
                    """, UUID.fromString(first), UUID.fromString(second));

            String higher = first.compareTo(second) > 0 ? first : second;
            String lower = higher.equals(first) ? second : first;
            JsonNode page = list(alice, BASIC, "?size=1");
            assertThat(page.path("totalElements").asLong()).isEqualTo(aliceTotal + 2);
            assertThat(page.path("items").get(0).path("id").asString()).isEqualTo(higher);
            assertThat(list(alice, BASIC, "?size=1&page=1").path("items").get(0).path("id").asString())
                    .isEqualTo(lower);

            JsonNode bobPage = list(bob, SECOND_BASIC, "");
            assertThat(bobPage.path("totalElements").asLong()).isEqualTo(bobTotal + 1);
            var bobItem = bobPage.path("items").valueStream()
                    .filter(item -> item.path("id").asString().equals(copy)).findFirst().orElseThrow();
            assertThat(bobItem.path("duplicateDetected").asBoolean()).isTrue();
            assertThat(json.readTree(get(bob, "/" + copy, SECOND_BASIC).body())).isEqualTo(bobItem);
            assertThat(bobItem.has("ownerId") || bobItem.has("storageKey")).isFalse();
            assertThat(bobCopy.path("sha256")).isEqualTo(aliceFirst.path("sha256"));
            assertThat(get(bob, "/" + first, SECOND_BASIC).statusCode()).isEqualTo(404);
            assertThat(get(bob, "/" + first + "/content", SECOND_BASIC).statusCode()).isEqualTo(404);
            assertThat(get(alice, "/" + copy + "/content", BASIC).statusCode()).isEqualTo(404);
            assertThat(get(alice, "/" + UUID.randomUUID(), BASIC).statusCode()).isEqualTo(404);
            assertThat(get(alice, "", null).statusCode()).isEqualTo(401);
            assertThat(get(alice, "?size=101", BASIC).statusCode()).isEqualTo(400);
            JsonNode empty = list(alice, BASIC, "?size=1&page=2147483647");
            assertThat(empty.path("items").isEmpty()).isTrue();
            assertThat(empty.path("totalElements").asLong()).isEqualTo(aliceTotal + 2);

            var original = alice.send(readRequest("/" + first + "/content", BASIC),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertThat(original.statusCode()).isEqualTo(200);
            assertThat(original.headers().firstValue("Content-Type")).contains("application/pdf");
            assertThat(original.headers().firstValue("Content-Length")).contains(Long.toString(bytes.length));
            assertThat(original.headers().firstValue("Content-Disposition").orElseThrow()).startsWith("attachment;");
            assertThat(original.body()).isEqualTo(bytes);
        }
    }

    @Test
    void selectsTheHighestVersionAndKeepsDuplicateMatchesWithinTheWorkspace() throws Exception {
        byte[] bytes = pdf();
        try (var alice = client()) {
            JsonNode token = csrf(alice);
            UUID otherWorkspace = UUID.fromString(upload(alice, bytes, BASIC, token).path("id").asString());
            jdbc.update("UPDATE docgrid.document SET workspace_id = ? WHERE id = ?", UUID.randomUUID(), otherWorkspace);
            JsonNode document = upload(alice, bytes, BASIC, token);
            UUID id = UUID.fromString(document.path("id").asString());
            assertThat(document.path("duplicateDetected").asBoolean()).isFalse();
            assertThat(get(alice, "/" + otherWorkspace, BASIC).statusCode()).isEqualTo(404);
            assertThat(get(alice, "/" + otherWorkspace + "/content", BASIC).statusCode()).isEqualTo(404);

            UUID object = UUID.randomUUID();
            UUID latest = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO docgrid.stored_object (id, storage_key, sha256, size_bytes, created_at)
                    VALUES (?, ?, decode(repeat('07', 32), 'hex'), 1, now())
                    """, object, object + "/original.pdf");
            jdbc.update("""
                    INSERT INTO docgrid.document_version (id, document_id, object_id, version_no,
                        media_type, duplicate_detected_at_upload)
                    VALUES (?, ?, ?, 2, 'application/pdf', true)
                    """, latest, id, object);
            JsonNode detail = json.readTree(get(alice, "/" + id, BASIC).body());
            assertThat(detail.path("versionId").asString()).isEqualTo(latest.toString());
            assertThat(detail.path("duplicateDetected").asBoolean()).isTrue();
            JsonNode listItem = list(alice, BASIC, "").path("items").valueStream()
                    .filter(item -> item.path("id").asString().equals(id.toString())).findFirst().orElseThrow();
            assertThat(listItem).isEqualTo(detail);
        }
    }

    @Test
    void reportsAnUnavailableOriginalOnlyToItsOwner() throws Exception {
        try (var alice = client(); var bob = client()) {
            UUID id = UUID.fromString(upload(alice, pdf(), BASIC, csrf(alice)).path("id").asString());
            Path original = root().resolve(storageKey(id));
            Path backup = Files.move(original, original.resolveSibling("temporarily-unavailable.pdf"));
            try {
                assertThat(get(alice, "/" + id + "/content", BASIC).statusCode()).isEqualTo(503);
                assertThat(get(bob, "/" + id + "/content", SECOND_BASIC).statusCode()).isEqualTo(404);
            } finally {
                Files.move(backup, original);
            }
        }
    }

    @Test
    void promotionClaimLossReturns503WithoutPublishingMetadata()
            throws Exception {

        long documentsBefore = documentCount();

        long objectsBefore = jdbc.queryForObject(
                "SELECT count(*) FROM docgrid.stored_object",
                Long.class);

        long versionsBefore = jdbc.queryForObject(
                "SELECT count(*) FROM docgrid.document_version",
                Long.class);

        long filesBefore = fileCount();

        var attemptIdsBefore = new java.util.HashSet<>(
                jdbc.queryForList(
                        "SELECT id FROM docgrid.upload_attempt",
                        UUID.class));

        org.mockito.Mockito.doReturn(false)
                .when(uploadAttempts)
                .lockActiveStagingClaim(
                        org.mockito.ArgumentMatchers.any(UUID.class),
                        org.mockito.ArgumentMatchers.any(UUID.class),
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.eq(1L));

        UUID attemptId = null;

        try (var http = client()) {
            var response = post(
                    http,
                    "promotion-claim-lost.pdf",
                    pdf(),
                    BASIC,
                    csrf(http));

            var newAttempts = jdbc.queryForList(
                    "SELECT id FROM docgrid.upload_attempt",
                    UUID.class);

            newAttempts.removeAll(attemptIdsBefore);

            assertThat(newAttempts).hasSize(1);
            attemptId = newAttempts.get(0);

            org.mockito.Mockito.verify(uploadAttempts)
                    .lockActiveStagingClaim(
                            org.mockito.ArgumentMatchers.eq(attemptId),
                            org.mockito.ArgumentMatchers.any(UUID.class),
                            org.mockito.ArgumentMatchers.anyString(),
                            org.mockito.ArgumentMatchers.eq(1L));

            assertThat(documentCount())
                    .isEqualTo(documentsBefore);

            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM docgrid.stored_object",
                    Long.class)).isEqualTo(objectsBefore);

            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM docgrid.document_version",
                    Long.class)).isEqualTo(versionsBefore);

            assertThat(fileCount()).isEqualTo(filesBefore);

            var attempt = jdbc.queryForMap("""
                    SELECT state, claim_token, cleanup_attempts,
                           storage_key, published_at
                    FROM docgrid.upload_attempt
                    WHERE id = ?
                    """, attemptId);

            assertThat(attempt.get("state"))
                    .isEqualTo("STAGING");

            assertThat(((Number) attempt.get("claim_token")).longValue())
                    .isEqualTo(1L);

            assertThat(((Number) attempt.get("cleanup_attempts")).intValue())
                    .isZero();

            assertThat(attempt.get("published_at")).isNull();

            assertThat(Files.notExists(root().resolve(
                    (String) attempt.get("storage_key")))).isTrue();

            // Make the retained attempt eligible for later recovery.
            jdbc.update("""
                    UPDATE docgrid.upload_attempt
                    SET lease_expires_at =
                        clock_timestamp() - interval '1 second'
                    WHERE id = ?
                    """, attemptId);

            UUID retainedAttemptId = attemptId;

            assertThat(uploadAttempts.findRecoveryCandidates(100))
                    .anyMatch(candidate ->
                            candidate.attemptId().equals(retainedAttemptId));

            assertThat(response.statusCode())
                    .as(response.body())
                    .isEqualTo(503);

        } finally {
            org.mockito.Mockito.reset(uploadAttempts);

            if (attemptId != null) {
                jdbc.update("""
                        DELETE FROM docgrid.upload_attempt
                        WHERE id = ?
                          AND state = 'STAGING'
                        """, attemptId);
            }
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void reconcilesAmbiguousCommitOutcome(
            boolean commitFirst,
            @Autowired com.codeforgelabs.docgrid.storage.LocalUploadStorage storage,
            @Autowired com.codeforgelabs.docgrid.storage.ObjectFileLock objectLock,
            @Autowired com.codeforgelabs.docgrid.document.application.UploadRecoveryCoordinator recovery,
            @Autowired org.springframework.transaction.PlatformTransactionManager realManager)
            throws Exception {

        class LostAcknowledgementManager
                implements org.springframework.transaction.PlatformTransactionManager {

            private org.springframework.transaction.TransactionStatus target;
            private boolean injected;

            @Override
            public org.springframework.transaction.TransactionStatus getTransaction(
                    org.springframework.transaction.TransactionDefinition definition) {

                var status = realManager.getTransaction(definition);

                // Metadata publication uses a five-second timeout.
                // Promotion uses a separate thirty-second transaction.
                if (definition != null && definition.getTimeout() == 5) {
                    target = status;
                }

                return status;
            }

            @Override
            public void commit(
                    org.springframework.transaction.TransactionStatus status) {

                if (status == target && !commitFirst) {
                    realManager.rollback(status);
                } else {
                    realManager.commit(status);
                }

                if (status == target) {
                    injected = true;

                    throw new org.springframework.transaction.TransactionSystemException(
                            "Synthetic lost commit acknowledgement");
                }
            }

            @Override
            public void rollback(
                    org.springframework.transaction.TransactionStatus status) {

                realManager.rollback(status);
            }
        }

        var manager = new LostAcknowledgementManager();

        var service =
                new com.codeforgelabs.docgrid.document.application.DocumentUploadService(
                        storage,
                        uploadAttempts,
                        recovery,
                        objectLock,
                        jdbc,
                        manager);

        byte[] bytes = pdf();

        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(bytes);

        long before = documentCount();

        var attemptIdsBefore = new java.util.HashSet<>(
                jdbc.queryForList(
                        "SELECT id FROM docgrid.upload_attempt",
                        UUID.class));

        assertThatThrownBy(() ->
                service.upload(
                        new java.io.ByteArrayInputStream(bytes),
                        1024 * 1024,
                        "ambiguous-commit.pdf",
                        "upload-fixture"))
                .isInstanceOfSatisfying(
                        org.springframework.web.server.ResponseStatusException.class,
                        failure -> assertThat(failure.getStatusCode().value())
                                .isEqualTo(503));

        assertThat(manager.injected)
                .as("Failure injected after real commit or rollback")
                .isTrue();

        if (!commitFirst) {

            assertThat(documentCount()).isEqualTo(before);

            assertThat(jdbc.queryForObject("""
                    SELECT count(*)
                    FROM docgrid.stored_object
                    WHERE sha256 = ?
                    """, Long.class, digest)).isZero();

            var newAttempts = jdbc.queryForList(
                    "SELECT id FROM docgrid.upload_attempt",
                    UUID.class);

            newAttempts.removeAll(attemptIdsBefore);

            assertThat(newAttempts).hasSize(1);

            UUID attemptId = newAttempts.get(0);

            var attempt = jdbc.queryForMap("""
                    SELECT object_id, storage_key, state,
                           claim_token, cleanup_attempts
                    FROM docgrid.upload_attempt
                    WHERE id = ?
                    """, attemptId);

            UUID objectId = (UUID) attempt.get("object_id");
            String key = (String) attempt.get("storage_key");

            assertThat(attempt.get("state")).isEqualTo("READY");
            assertThat(Files.readAllBytes(root().resolve(key)))
                    .isEqualTo(bytes);

            assertThat(recovery.recover(attemptId, objectId, key))
                    .isFalse();

            // Accelerate expiry in the isolated test fixture.
            assertThat(jdbc.update("""
                    UPDATE docgrid.upload_attempt
                    SET lease_expires_at =
                        clock_timestamp() - interval '1 second'
                    WHERE id = ?
                    """, attemptId)).isEqualTo(1);

            assertThat(recovery.recover(attemptId, objectId, key))
                    .isTrue();

            assertThat(root().resolve(key)).doesNotExist();

            var reclaimed = jdbc.queryForMap("""
                    SELECT state, claim_token, cleanup_attempts
                    FROM docgrid.upload_attempt
                    WHERE id = ?
                    """, attemptId);

            assertThat(reclaimed.get("state"))
                    .isEqualTo("RECLAIMED");

            assertThat(((Number) reclaimed.get("claim_token")).longValue())
                    .isEqualTo(2L);

            assertThat(((Number) reclaimed.get("cleanup_attempts")).intValue())
                    .isEqualTo(1);

            assertThat(documentCount()).isEqualTo(before);

            System.out.println(
                    "RESULT=AMBIGUOUS_ROLLBACK_RECOVERED");

            return;
        }

        assertThat(documentCount())
                .isEqualTo(before + 1);

        var persisted = jdbc.queryForMap("""
                SELECT a.id AS attempt_id,
                       a.state,
                       a.claim_token,
                       a.cleanup_attempts,
                       o.id AS object_id,
                       o.storage_key,
                       d.id AS document_id
                FROM docgrid.upload_attempt a
                JOIN docgrid.stored_object o ON o.id = a.object_id
                JOIN docgrid.document_version v ON v.object_id = o.id
                JOIN docgrid.document d ON d.id = v.document_id
                WHERE o.sha256 = ?
                """, digest);

        UUID attemptId = (UUID) persisted.get("attempt_id");
        UUID objectId = (UUID) persisted.get("object_id");
        UUID documentId = (UUID) persisted.get("document_id");

        String key = (String) persisted.get("storage_key");

        assertThat(persisted.get("state"))
                .isEqualTo("PUBLISHED");

        assertThat(((Number) persisted.get("claim_token")).longValue())
                .isEqualTo(1L);

        assertThat(((Number) persisted.get("cleanup_attempts")).intValue())
                .isZero();

        assertThat(Files.readAllBytes(root().resolve(key)))
                .isEqualTo(bytes);

        // Recovery must not reclaim an already-published original.
        assertThat(recovery.recover(attemptId, objectId, key))
                .isFalse();

        assertThat(Files.readAllBytes(root().resolve(key)))
                .isEqualTo(bytes);

        // A committed document must remain accessible to its owner.
        try (var http = client()) {

            var response = http.send(
                    readRequest("/" + documentId + "/content", BASIC),
                    HttpResponse.BodyHandlers.ofByteArray());

            assertThat(response.statusCode())
                    .isEqualTo(200);

            assertThat(response.body())
                    .isEqualTo(bytes);
        }

        System.out.println("RESULT=AMBIGUOUS_COMMIT_ORIGINAL_PRESERVED");
    }

    @Test
    @org.junit.jupiter.api.Timeout(60)
    void expiredStagingClaimCannotPromoteOrRaceRecovery(
            @Autowired com.codeforgelabs.docgrid.document.application.DocumentUploadService service,
            @Autowired com.codeforgelabs.docgrid.document.application.UploadRecoveryCoordinator recovery)
            throws Exception {

        byte[] bytes = pdf();

        long documentsBefore = documentCount();

        var attemptsBefore = new java.util.HashSet<>(
                jdbc.queryForList(
                        "SELECT id FROM docgrid.upload_attempt",
                        UUID.class));

        CountDownLatch staged = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        var input = new java.io.InputStream() {

            private boolean supplied;

            @Override
            public int read() {
                throw new UnsupportedOperationException();
            }

            @Override
            public int read(byte[] buffer, int offset, int length)
                    throws IOException {

                if (!supplied) {
                    supplied = true;
                    System.arraycopy(bytes, 0, buffer, offset, bytes.length);
                    return bytes.length;
                }

                staged.countDown();

                try {
                    if (!release.await(20, TimeUnit.SECONDS)) {
                        throw new IOException(
                                "Staging release timed out");
                    }
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new IOException(failure);
                }

                return -1;
            }
        };

        try (var executor = Executors.newFixedThreadPool(2)) {

            try {
                var uploader = executor.submit(() ->
                        service.upload(
                                input, 1024 * 1024,
                                "expired-staging.pdf",
                                "upload-fixture"));

                assertThat(staged.await(10, TimeUnit.SECONDS))
                        .isTrue();

                var newAttempts = jdbc.queryForList(
                        "SELECT id FROM docgrid.upload_attempt",
                        UUID.class);

                newAttempts.removeAll(attemptsBefore);

                assertThat(newAttempts).hasSize(1);

                UUID attemptId = newAttempts.get(0);

                var attempt = jdbc.queryForMap("""
                        SELECT object_id, storage_key, state
                        FROM docgrid.upload_attempt
                        WHERE id = ?
                        """, attemptId);

                UUID objectId = (UUID) attempt.get("object_id");
                String key = (String) attempt.get("storage_key");

                Path stagedFile = root().resolve(
                        ".upload-" + objectId + ".part");

                assertThat(attempt.get("state"))
                        .isEqualTo("STAGING");

                assertThat(Files.readAllBytes(stagedFile))
                        .isEqualTo(bytes);

                assertThat(recovery.recover(
                        attemptId, objectId, key)).isFalse();

                assertThat(jdbc.update("""
                        UPDATE docgrid.upload_attempt
                        SET lease_expires_at =
                            clock_timestamp() - interval '1 second'
                        WHERE id = ?
                        """, attemptId)).isEqualTo(1);

                var reclaimer = executor.submit(() ->
                        recovery.recover(
                                attemptId, objectId, key));

                long deadline = System.nanoTime()
                        + Duration.ofSeconds(10).toNanos();

                String observed = null;

                while (System.nanoTime() < deadline) {

                    observed = jdbc.queryForObject("""
                            SELECT state
                            FROM docgrid.upload_attempt
                            WHERE id = ?
                            """, String.class, attemptId);

                    if ("RECLAIM_PENDING".equals(observed)) {
                        break;
                    }

                    Thread.sleep(20);
                }

                assertThat(observed)
                        .isEqualTo("RECLAIM_PENDING");

                // Recovery owns the DB claim but cannot access the
                // filesystem while the staging uploader holds its lock.
                assertThat(reclaimer.isDone()).isFalse();

                assertThat(Files.readAllBytes(stagedFile))
                        .isEqualTo(bytes);

                release.countDown();

                assertThatThrownBy(() ->
                        uploader.get(10, TimeUnit.SECONDS))
                        .isInstanceOfSatisfying(
                                java.util.concurrent.ExecutionException.class,
                                failure -> assertThat(failure.getCause())
                                        .isInstanceOfSatisfying(
                                                org.springframework.web.server.ResponseStatusException.class,
                                                status -> assertThat(
                                                        status.getStatusCode().value())
                                                        .isEqualTo(503)));

                assertThat(reclaimer.get(10, TimeUnit.SECONDS))
                        .isTrue();

                assertThat(stagedFile).doesNotExist();
                assertThat(root().resolve(key)).doesNotExist();

                assertThat(documentCount())
                        .isEqualTo(documentsBefore);

                assertThat(jdbc.queryForObject("""
                        SELECT state
                        FROM docgrid.upload_attempt
                        WHERE id = ?
                        """, String.class, attemptId))
                        .isEqualTo("RECLAIMED");

                System.out.println(
                        "RESULT=EXPIRED_STAGING_CLAIM_SAFELY_FENCED");

            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void extractsNativeTextThroughAuthenticatedApi() throws Exception {

        try (var alice = client()) {

            var token = csrf(alice);

            var uploaded = upload(
                    alice,
                    textPdf("Native extraction works", 1),
                    BASIC,
                    token);

            String id = uploaded.path("id").asString();

            var response = extractText(alice, id, BASIC, token);

            assertThat(response.statusCode())
                    .as(response.body())
                    .isEqualTo(200);

            var result = json.readTree(response.body());

            assertThat(result.path("documentId").asString())
                    .isEqualTo(id);

            assertThat(result.path("outcome").asString())
                    .isEqualTo("EXTRACTED");

            assertThat(result.path("text").asString().strip())
                    .isEqualTo("Native extraction works");

            assertThat(response.headers()
                    .firstValue("Cache-Control").orElse(""))
                    .contains("no-store");
        }
    }

    @Test
    void returnsOcrRequiredForImageOnlyPdf() throws Exception {

        var image = new java.awt.image.BufferedImage(
                100, 40,
                java.awt.image.BufferedImage.TYPE_INT_RGB);

        var graphics = image.createGraphics();

        try {
            graphics.drawString("Scanned", 10, 20);
        } finally {
            graphics.dispose();
        }

        byte[] pdfBytes;

        try (var document = new PDDocument();
             var output = new ByteArrayOutputStream()) {

            var page = new PDPage();
            document.addPage(page);

            var embedded =
                    org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory
                            .createFromImage(document, image);

            try (var content =
                    new org.apache.pdfbox.pdmodel.PDPageContentStream(
                            document, page)) {

                content.drawImage(embedded, 50, 600);
            }

            document.save(output);
            pdfBytes = output.toByteArray();
        }

        try (var alice = client()) {

            var token = csrf(alice);

            var uploaded = upload(
                    alice, pdfBytes, BASIC, token);

            var response = extractText(
                    alice,
                    uploaded.path("id").asString(),
                    BASIC,
                    token);

            assertThat(response.statusCode())
                    .as(response.body()).isEqualTo(200);

            var result = json.readTree(response.body());

            assertThat(result.path("outcome").asString())
                    .isEqualTo("OCR_REQUIRED");

            assertThat(result.path("text").asString())
                    .isEmpty();
        }
    }

    @Test
    void extractionEnforcesOwnershipAuthenticationAndCsrf()
            throws Exception {

        try (var alice = client();
             var bob = client();
             var anonymous = client()) {

            var aliceToken = csrf(alice);
            var bobToken = csrf(bob, SECOND_BASIC);

            var uploaded = upload(
                    alice, textPdf("Private text", 1),
                    BASIC, aliceToken);

            String id = uploaded.path("id").asString();

            assertThat(extractText(
                    bob, id, SECOND_BASIC, bobToken)
                    .statusCode()).isEqualTo(404);

            assertThat(extractText(
                    alice, UUID.randomUUID().toString(),
                    BASIC, aliceToken)
                    .statusCode()).isEqualTo(404);

            assertThat(extractText(
                    anonymous, id, null, null)
                    .statusCode()).isEqualTo(401);

            assertThat(extractText(
                    alice, id, BASIC, null)
                    .statusCode()).isEqualTo(403);
        }
    }

    @Test
    void extractionRejectsPageAndOutputLimits() throws Exception {

        try (var alice = client()) {

            var token = csrf(alice);

            var tooManyPages = upload(
                    alice, textPdf("Page limit", 101),
                    BASIC, token);

            assertThat(extractText(
                    alice,
                    tooManyPages.path("id").asString(),
                    BASIC,
                    token).statusCode()).isEqualTo(422);

            var tooMuchText = upload(
                    alice, textPdf("abcdefghij ".repeat(30), 1),
                    BASIC, token);

            assertThat(extractText(
                    alice,
                    tooMuchText.path("id").asString(),
                    BASIC,
                    token).statusCode()).isEqualTo(422);
        }
    }

    @Test
    void extractionDistinguishesMissingAndCorruptedOriginals()
            throws Exception {

        try (var alice = client(); var bob = client()) {

            var token = csrf(alice);
            var bobToken = csrf(bob, SECOND_BASIC);

            byte[] bytes = textPdf("Original text", 1);

            var uploaded = upload(alice, bytes, BASIC, token);

            String id = uploaded.path("id").asString();

            Path original = root().resolve(
                    storageKey(UUID.fromString(id)));

            Path backup = original.resolveSibling("original.backup");

            Files.move(original, backup);

            try {

                assertThat(extractText(alice, id, BASIC, token)
                        .statusCode()).isEqualTo(503);

                assertThat(extractText(bob, id, SECOND_BASIC, bobToken)
                        .statusCode()).isEqualTo(404);

            } finally {

                Files.move(backup, original);
            }

            // Preserve file length to exercise SHA-256 verification.
            // Integrity verification must reject corruption before parsing.
            byte[] malformed = new byte[bytes.length];

            java.util.Arrays.fill(malformed, (byte) 'x');

            Files.write(original, malformed);

            try {

                assertThat(extractText(alice, id, BASIC, token)
                        .statusCode()).isEqualTo(500);

            } finally {

                Files.write(original, bytes);
            }

            assertThat(extractText(alice, id, BASIC, token)
                    .statusCode()).isEqualTo(200);
        }
    }

    private HttpResponse<String> extractText(
            HttpClient client,
            String id,
            String authorization,
            JsonNode csrf) throws Exception {

        var request = HttpRequest.newBuilder(
                        url("/api/v1/documents/" + id + "/extract-text"))
                .timeout(Duration.ofSeconds(40))
                .POST(HttpRequest.BodyPublishers.noBody());

        if (authorization != null) {
            request.header("Authorization", authorization);
        }

        if (csrf != null) {

            request.header(
                    csrf.path("headerName").asString(),
                    csrf.path("token").asString());
        }

        return client.send(
                request.build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static byte[] textPdf(String text, int pages)
            throws IOException {

        try (var document = new PDDocument();
             var output = new ByteArrayOutputStream()) {

            for (int i = 0; i < pages; i++) {

                var page = new PDPage();
                document.addPage(page);

                try (var content =
                        new org.apache.pdfbox.pdmodel.PDPageContentStream(
                                document, page)) {

                    content.beginText();

                    content.setFont(
                            new org.apache.pdfbox.pdmodel.font.PDType1Font(
                                    org.apache.pdfbox.pdmodel.font.Standard14Fonts
                                            .FontName.HELVETICA),
                            12);

                    content.newLineAtOffset(50, 700);
                    content.showText(text);
                    content.endText();
                }
            }

            document.save(output);

            return output.toByteArray();
        }
    }

    private JsonNode upload(HttpClient client, byte[] bytes, String authorization, JsonNode token) throws Exception {
        var response = post(client, "fixture.pdf", bytes, authorization, token);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return json.readTree(response.body());
    }

    private JsonNode list(HttpClient client, String authorization, String query) throws Exception {
        var response = get(client, query, authorization);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json.readTree(response.body());
    }

    private HttpResponse<String> get(HttpClient client, String path, String authorization) throws Exception {
        return client.send(readRequest(path, authorization), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest readRequest(String path, String authorization) {
        var request = HttpRequest.newBuilder(url("/api/v1/documents" + path)).timeout(Duration.ofSeconds(10)).GET();
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return request.build();
    }

    @Test
    void queuedJobCancellationIsIdempotent()
            throws Exception {

        try (var http = client()) {

            var token = csrf(http);
            UUID job = createCancellationJob(http, token);

            var first = cancelJob(
                    http, BASIC, token, job);

            assertThat(first.statusCode())
                    .as(first.body()).isEqualTo(200);

            assertThat(json.readTree(first.body())
                    .path("id").asString())
                    .isEqualTo(job.toString());

            assertThat(json.readTree(first.body())
                    .path("state").asString())
                    .isEqualTo("CANCELLED");

            assertThat(first.headers()
                    .firstValue("Cache-Control")
                    .orElse(""))
                    .contains("no-store");

            var repeated = cancelJob(
                    http, BASIC, token, job);

            assertThat(repeated.statusCode())
                    .isEqualTo(200);

            assertThat(json.readTree(repeated.body())
                    .path("state").asString())
                    .isEqualTo("CANCELLED");

            assertThat(cancellationJobState(job))
                    .isEqualTo("CANCELLED");

            assertThat(jdbc.queryForObject("""
                    SELECT attempt_count
                    FROM docgrid.processing_job
                    WHERE id = ?
                    """, Integer.class, job))
                    .isZero();

            System.out.println(
                    "HTTP_CANCEL_QUEUED job=" + job
                    + " repeated=true attempts=0");
        }
    }

    @Test
    void cancellationRejectsAnotherOwner()
            throws Exception {

        try (var owner = client();
             var other = client()) {

            var token = csrf(owner);
            var otherToken = csrf(other, SECOND_BASIC);

            UUID job = createCancellationJob(owner, token);

            var response = cancelJob(
                    other, SECOND_BASIC, otherToken, job);

            assertThat(response.statusCode())
                    .as(response.body()).isEqualTo(404);

            assertThat(cancellationJobState(job))
                    .isEqualTo("QUEUED");
        }
    }

    @Test
    void cancellationRejectsUnknownJob()
            throws Exception {

        try (var http = client()) {

            var token = csrf(http);

            var response = cancelJob(
                    http, BASIC, token, UUID.randomUUID());

            assertThat(response.statusCode())
                    .as(response.body()).isEqualTo(404);
        }
    }

    @Test
    void cancellationRequiresAuthentication()
            throws Exception {

        try (var owner = client();
             var anonymous = client()) {

            UUID job = createCancellationJob(
                    owner, csrf(owner));

            var response = cancelJob(
                    anonymous, null, null, job);

            assertThat(response.statusCode())
                    .as(response.body()).isEqualTo(401);

            assertThat(cancellationJobState(job))
                    .isEqualTo("QUEUED");
        }
    }

    @Test
    void cancellationRequiresCsrfToken()
            throws Exception {

        try (var http = client()) {

            UUID job = createCancellationJob(
                    http, csrf(http));

            var response = cancelJob(
                    http, BASIC, null, job);

            assertThat(response.statusCode())
                    .as(response.body()).isEqualTo(403);

            assertThat(cancellationJobState(job))
                    .isEqualTo("QUEUED");
        }
    }

    @Test
    void runningJobCancellationIsCooperative()
            throws Exception {

        try (var http = client()) {

            var token = csrf(http);

            UUID job = createCancellationJob(http, token);
            UUID lease = UUID.randomUUID();

            seedCancellationAttempt(job, lease, "RUNNING");

            var response = cancelJob(
                    http, BASIC, token, job);

            assertThat(response.statusCode())
                    .as(response.body()).isEqualTo(202);

            assertThat(json.readTree(response.body())
                    .path("state").asString())
                    .isEqualTo("CANCEL_REQUESTED");

            var repeated = cancelJob(
                    http, BASIC, token, job);

            assertThat(repeated.statusCode())
                    .isEqualTo(202);

            assertThat(cancellationJobState(job))
                    .isEqualTo("CANCEL_REQUESTED");

            assertThat(jdbc.queryForObject("""
                    SELECT lease_token
                    FROM docgrid.processing_job
                    WHERE id = ?
                    """, UUID.class, job))
                    .isEqualTo(lease);

            System.out.println(
                    "HTTP_CANCEL_RUNNING job=" + job
                    + " repeated=true leasePreserved=true");
        }
    }

    @Test
    void cancellationRejectsTerminalJobs()
            throws Exception {

        try (var http = client()) {

            var token = csrf(http);

            for (String state :
                    java.util.List.of("SUCCEEDED", "FAILED")) {

                UUID job = createCancellationJob(http, token);

                seedCancellationAttempt(
                        job, UUID.randomUUID(), state);

                var response = cancelJob(
                        http, BASIC, token, job);

                assertThat(response.statusCode())
                        .as(response.body()).isEqualTo(409);

                assertThat(cancellationJobState(job))
                        .isEqualTo(state);
            }
        }
    }

    private UUID createCancellationJob(
            HttpClient http,
            tools.jackson.databind.JsonNode token)
            throws Exception {

        var upload = post(
                http, "cancellation.pdf",
                pdf(), BASIC, token);

        assertThat(upload.statusCode())
                .as(upload.body()).isEqualTo(201);

        String version = json.readTree(upload.body())
                .path("versionId").asString();

        var response = submitJob(
                http, BASIC, token,
                UUID.randomUUID().toString(), version);

        assertThat(response.statusCode())
                .as(response.body()).isEqualTo(202);

        UUID job = UUID.fromString(
                json.readTree(response.body())
                        .path("id").asString());

        assertThat(cancellationJobState(job))
                .isEqualTo("QUEUED");

        return job;
    }

    private HttpResponse<String> cancelJob(
            HttpClient http,
            String authorization,
            tools.jackson.databind.JsonNode token,
            UUID job) throws Exception {

        var request = HttpRequest.newBuilder(
                url("/api/v1/jobs/" + job + "/cancel"))
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.noBody());

        if (authorization != null) {

            request.header("Authorization", authorization);
        }

        if (token != null) {

            request.header(
                    token.path("headerName").asString(),
                    token.path("token").asString());
        }

        return http.send(
                request.build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private String cancellationJobState(UUID job) {

        return jdbc.queryForObject("""
                SELECT state
                FROM docgrid.processing_job
                WHERE id = ?
                """, String.class, job);
    }

    private void seedCancellationAttempt(
            UUID job, UUID token, String state)
            throws Exception {

        assertThat(jdbc.queryForObject(
                "SELECT current_database()", String.class))
                .isEqualTo("docgrid_test");

        boolean running = state.equals("RUNNING");

        try (var connection = dataSource.getConnection()) {

            connection.setAutoCommit(false);

            try {

                try (var statement =
                        connection.prepareStatement("""
                        UPDATE docgrid.processing_job
                        SET state = ?,
                            attempt_count = 1,
                            lease_token = ?,
                            lease_until = CASE WHEN ?
                                THEN clock_timestamp()
                                    + interval '60 seconds'
                                ELSE NULL END,
                            result_key = ?,
                            result_sha256 = ?,
                            result_size_bytes = ?,
                            error_code = ?,
                            updated_at = clock_timestamp()
                        WHERE id = ?
                          AND state = 'QUEUED'
                        """)) {

                    statement.setString(1, state);
                    statement.setObject(
                            2, running ? token : null);
                    statement.setBoolean(3, running);

                    boolean succeeded = state.equals("SUCCEEDED");
                    statement.setString(4,
                            succeeded
                                ? com.codeforgelabs.docgrid.storage.PublishedResult
                                        .keyFor(job, token)
                                : null);
                    // Synthetic descriptor for a terminal-state HTTP fixture.
                    statement.setBytes(5, succeeded ? new byte[32] : null);
                    if (succeeded) {
                        statement.setLong(6, 1L);
                    } else {
                        statement.setNull(6, java.sql.Types.BIGINT);
                    }

                    statement.setString(7,
                            state.equals("FAILED")
                                ? "INVALID_PDF"
                                : null);

                    statement.setObject(8, job);

                    assertThat(statement.executeUpdate())
                            .isEqualTo(1);
                }

                try (var statement =
                        connection.prepareStatement("""
                        INSERT INTO docgrid.job_attempt
                            (id, job_id, attempt_no,
                             worker_id, outcome, ended_at)
                        VALUES (?, ?, 1, 'http-fixture', ?,
                            CASE WHEN ? THEN NULL
                                 ELSE clock_timestamp() END)
                        """)) {

                    statement.setObject(1, token);
                    statement.setObject(2, job);
                    statement.setString(3, state);
                    statement.setBoolean(4, running);

                    assertThat(statement.executeUpdate())
                            .isEqualTo(1);
                }

                connection.commit();

            } catch (Exception | AssertionError failure) {

                connection.rollback();

                throw failure;
            }
        }
    }

    private static HttpClient client() {
        return HttpClient.newBuilder().cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private JsonNode csrf(HttpClient client) throws Exception {
        return csrf(client, BASIC);
    }

    private JsonNode csrf(HttpClient client, String authorization) throws Exception {
        var request = HttpRequest.newBuilder(url("/api/v1/csrf"))
                .header("Authorization", authorization).timeout(Duration.ofSeconds(10)).GET().build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json.readTree(response.body());
    }

    private HttpResponse<String> post(HttpClient client, String filename, byte[] bytes, String authorization,
            JsonNode csrf) throws Exception {
        String boundary = "docgrid-fixture-boundary";
        byte[] prefix = ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\""
                + filename + "\"\r\nContent-Type: application/octet-stream\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII);
        byte[] suffix = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.US_ASCII);
        var request = HttpRequest.newBuilder(url("/api/v1/documents"))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .timeout(Duration.ofSeconds(15))
                .POST(HttpRequest.BodyPublishers.ofByteArrays(List.of(prefix, bytes, suffix)));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        if (csrf != null) {
            request.header(csrf.path("headerName").asString(), csrf.path("token").asString());
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void jobSubmissionIsIdempotentAndOwnerScoped()
            throws Exception {

        try (var owner = client(); var other = client()) {
            var token = csrf(owner);
            var otherToken = csrf(other, SECOND_BASIC);

            var upload = post(owner, "job.pdf", pdf(), BASIC, token);
            assertThat(upload.statusCode()).isEqualTo(201);

            String version = json.readTree(upload.body())
                    .path("versionId").asString();

            String key = UUID.randomUUID().toString();

            var first = submitJob(owner, BASIC, token, key, version);
            assertThat(first.statusCode()).as(first.body()).isEqualTo(202);

            var job = json.readTree(first.body());
            String id = job.path("id").asString();

            assertThat(job.path("state").asString()).isEqualTo("QUEUED");
            assertThat(job.path("attemptCount").asInt()).isZero();
            assertThat(job.path("progressDone").asLong()).isZero();
            assertThat(first.headers().firstValue("Location"))
                    .contains("/api/v1/jobs/" + id);

            var replay = submitJob(owner, BASIC, token, key, version);
            assertThat(replay.statusCode()).isEqualTo(202);
            assertThat(json.readTree(replay.body()).path("id").asString())
                    .isEqualTo(id);

            var secondUpload = post(
                    owner, "another.pdf", pdf(), BASIC, token);
            assertThat(secondUpload.statusCode()).isEqualTo(201);

            String otherVersion = json.readTree(secondUpload.body())
                    .path("versionId").asString();

            var conflict = submitJob(
                    owner, BASIC, token, key, otherVersion);
            assertThat(conflict.statusCode()).isEqualTo(409);

            assertThat(readJob(owner, BASIC, id).statusCode())
                    .isEqualTo(200);

            assertThat(readJob(other, SECOND_BASIC, id).statusCode())
                    .isEqualTo(404);

            assertThat(submitJob(
                    other, SECOND_BASIC, otherToken, key, version)
                    .statusCode()).isEqualTo(404);

            var foreignUpload = post(
                    other, "foreign.pdf", pdf(), SECOND_BASIC, otherToken);
            assertThat(foreignUpload.statusCode()).isEqualTo(201);

            String foreignVersion = json.readTree(foreignUpload.body())
                    .path("versionId").asString();

            var independent = submitJob(
                    other, SECOND_BASIC, otherToken, key, foreignVersion);

            assertThat(independent.statusCode()).isEqualTo(202);
            assertThat(json.readTree(independent.body()).path("id").asString())
                    .isNotEqualTo(id);

            assertThat(submitJob(
                    owner, BASIC, token, "", version).statusCode())
                    .isEqualTo(400);

            assertThat(submitJob(
                    owner, BASIC, null,
                    UUID.randomUUID().toString(), version).statusCode())
                    .isEqualTo(403);

            assertThat(readJob(owner, null, id).statusCode())
                    .isEqualTo(401);
        }
    }

    @Test
    void concurrentJobSubmissionsCommitExactlyOneJob()
            throws Exception {

        try (var first = client();
             var second = client();
             var executor = Executors.newFixedThreadPool(2)) {

            var firstToken = csrf(first);
            var secondToken = csrf(second);

            var upload = post(
                    first, "concurrent-job.pdf", pdf(), BASIC, firstToken);

            assertThat(upload.statusCode()).isEqualTo(201);

            String version = json.readTree(upload.body())
                    .path("versionId").asString();

            String key = UUID.randomUUID().toString();

            var ready = new CountDownLatch(2);
            var start = new CountDownLatch(1);

            var a = executor.submit(() -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Barrier timeout");
                }
                return submitJob(first, BASIC, firstToken, key, version);
            });

            var b = executor.submit(() -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Barrier timeout");
                }
                return submitJob(second, BASIC, secondToken, key, version);
            });

            try {
                assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            } finally {
                start.countDown();
            }

            var resultA = a.get(20, TimeUnit.SECONDS);
            var resultB = b.get(20, TimeUnit.SECONDS);

            assertThat(resultA.statusCode()).as(resultA.body()).isEqualTo(202);
            assertThat(resultB.statusCode()).as(resultB.body()).isEqualTo(202);

            assertThat(json.readTree(resultA.body()).path("id").asString())
                    .isEqualTo(json.readTree(resultB.body()).path("id").asString());

            assertThat(jdbc.queryForObject("""
                    SELECT count(*)
                    FROM docgrid.processing_job
                    WHERE version_id = ?
                    """, Long.class, UUID.fromString(version)))
                    .isEqualTo(1L);

            assertThat(jdbc.queryForObject("""
                    SELECT count(*)
                    FROM docgrid.idempotency_record
                    WHERE key = ?
                    """, Long.class, key))
                    .isEqualTo(1L);
        }
    }

    @Test
    void failedIdempotencyInsertRollsBackJob()
            throws Exception {

        try (var http = client()) {
            var token = csrf(http);

            var upload = post(
                    http, "rollback-job.pdf", pdf(), BASIC, token);

            assertThat(upload.statusCode()).isEqualTo(201);

            String version = json.readTree(upload.body())
                    .path("versionId").asString();

            String key = UUID.randomUUID().toString();

            // Disposable Testcontainers database only.
            jdbc.execute("""
                    ALTER TABLE docgrid.idempotency_record
                    ADD CONSTRAINT test_reject_idempotency
                    CHECK (key <> '%s')
                    """.formatted(key));

            try {
                var rejected = submitJob(
                        http, BASIC, token, key, version);

                assertThat(rejected.statusCode()).isEqualTo(503);

                assertThat(jdbc.queryForObject("""
                        SELECT count(*)
                        FROM docgrid.processing_job
                        WHERE version_id = ?
                        """, Long.class, UUID.fromString(version)))
                        .isZero();

                assertThat(jdbc.queryForObject("""
                        SELECT count(*)
                        FROM docgrid.idempotency_record
                        WHERE key = ?
                        """, Long.class, key))
                        .isZero();

            } finally {
                jdbc.execute("""
                        ALTER TABLE docgrid.idempotency_record
                        DROP CONSTRAINT test_reject_idempotency
                        """);
            }

            assertThat(submitJob(
                    http, BASIC, token, key, version).statusCode())
                    .isEqualTo(202);
        }
    }

    private HttpResponse<String> submitJob(
            HttpClient client,
            String auth,
            JsonNode csrf,
            String key,
            String version) throws Exception {

        String body = """
                {"versionId":"%s","type":"EXTRACT_TEXT"}
                """.formatted(version);

        var request = HttpRequest.newBuilder(url("/api/v1/jobs"))
                .header("Content-Type", "application/json")
                .header("Authorization", auth)
                .header("Idempotency-Key", key)
                .timeout(Duration.ofSeconds(15))
                .POST(HttpRequest.BodyPublishers.ofString(body));

        if (csrf != null) {
            request.header(
                    csrf.path("headerName").asString(),
                    csrf.path("token").asString());
        }

        return client.send(
                request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> readJob(
            HttpClient client, String auth, String id)
            throws Exception {

        var request = HttpRequest.newBuilder(url("/api/v1/jobs/" + id))
                .timeout(Duration.ofSeconds(10))
                .GET();

        if (auth != null) {
            request.header("Authorization", auth);
        }

        return client.send(
                request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI url(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private long documentCount() {
        return jdbc.queryForObject("SELECT count(*) FROM docgrid.document", Long.class);
    }

    private String storageKey(UUID documentId) {
        return jdbc.queryForObject("""
                SELECT o.storage_key
                FROM docgrid.stored_object o JOIN docgrid.document_version v ON v.object_id = o.id
                WHERE v.document_id = ?
                """, String.class, documentId);
    }

    private static long fileCount() throws IOException {
        if (!Files.isDirectory(root())) {
            return 0;
        }
        try (var paths = Files.walk(root())) {
            return paths
                    .filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().equals("original.pdf"))
                    .count();
        }
    }

    private static Path root() {
        return temp.resolve("uploads");
    }

    private static byte[] pdf() throws IOException {
        try (var document = new PDDocument(); var bytes = new ByteArrayOutputStream()) {
            document.getDocumentInformation().setTitle(UUID.randomUUID().toString());
            document.addPage(new PDPage());
            document.save(bytes);
            return bytes.toByteArray();
        }
    }
}
