package com.codeforgelabs.docgrid;

import static org.assertj.core.api.Assertions.assertThat;

import java.awt.image.BufferedImage;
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
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@ActiveProfiles("dev")
@Import(PostgreSqlMigrationTests.ContainerConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS,
        properties = {
            "DOCGRID_DB_RUNTIME_PASSWORD=test",
            "DOCGRID_DB_MIGRATION_PASSWORD=test",
            "spring.security.user.name=upload-fixture",
            "spring.security.user.password=local-upload-fixture",
            "DOCGRID_DEV_SECOND_USER=second-fixture",
            "DOCGRID_DEV_SECOND_PASSWORD=local-second-fixture",
            "docgrid.extraction.max-pages=2",
            "docgrid.extraction.max-text-bytes=128",
            "spring.servlet.multipart.max-file-size=1MB",
            "spring.servlet.multipart.max-request-size=2MB"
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

    private final int port;
    private final JdbcTemplate jdbc;
    private final JsonMapper json = new JsonMapper();

    @Autowired
    DocumentUploadTests(@LocalServerPort int port, JdbcTemplate jdbc) {
        this.port = port;
        this.jdbc = jdbc;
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
    void extractsOwnerTextAndFlagsImageOnlyPdfWithoutRunningOcr() throws Exception {
        try (var alice = client(); var bob = client()) {
            JsonNode token = csrf(alice);
            String textId = upload(alice, extractionPdf("Native fixture text", 1, false), BASIC, token)
                    .path("id").asString();
            String scannedId = upload(alice, extractionPdf("", 1, true), BASIC, token).path("id").asString();

            long started = System.nanoTime();
            var nativeResponse = extract(alice, textId, BASIC, token);
            long nativeMillis = Duration.ofNanos(System.nanoTime() - started).toMillis();
            assertThat(nativeResponse.statusCode()).isEqualTo(200);
            JsonNode nativeResult = json.readTree(nativeResponse.body());
            assertThat(nativeResult.path("documentId").asString()).isEqualTo(textId);
            assertThat(nativeResult.path("outcome").asString()).isEqualTo("EXTRACTED");
            assertThat(nativeResult.path("text").asString().strip()).isEqualTo("Native fixture text");

            started = System.nanoTime();
            var scanResponse = extract(alice, scannedId, BASIC, token);
            long scanMillis = Duration.ofNanos(System.nanoTime() - started).toMillis();
            assertThat(scanResponse.statusCode()).isEqualTo(200);
            JsonNode scanResult = json.readTree(scanResponse.body());
            assertThat(scanResult.path("outcome").asString()).isEqualTo("OCR_REQUIRED");
            assertThat(scanResult.path("text").asString()).isEmpty();
            System.out.printf("DG-009 local HTTP fixture timing: native %d ms, image-only %d ms%n",
                    nativeMillis, scanMillis);

            assertThat(extract(bob, textId, SECOND_BASIC, csrf(bob, SECOND_BASIC)).statusCode()).isEqualTo(404);
            assertThat(extract(alice, textId, BASIC, null).statusCode()).isEqualTo(403);
            assertThat(extract(bob, textId, null, null).statusCode()).isEqualTo(401);
        }
    }

    @Test
    void rejectsCorruptOriginalAndPdfLimits() throws Exception {
        try (var alice = client()) {
            JsonNode token = csrf(alice);
            String manyPages = upload(alice, extractionPdf("Page", 3, false), BASIC, token).path("id").asString();
            String tooMuchText = upload(alice, extractionPdf("é".repeat(80), 1, false), BASIC, token)
                    .path("id").asString();
            var pageError = extract(alice, manyPages, BASIC, token);
            assertThat(pageError.statusCode()).isEqualTo(422);
            assertThat(pageError.body()).contains("page limit");
            var textError = extract(alice, tooMuchText, BASIC, token);
            assertThat(textError.statusCode()).isEqualTo(422);
            assertThat(textError.body()).contains("byte limit");

            byte[] bytes = extractionPdf("Will become corrupt", 1, false);
            UUID id = UUID.fromString(upload(alice, bytes, BASIC, token).path("id").asString());
            Path original = root().resolve(storageKey(id));
            try {
                Files.write(original, new byte[bytes.length]);
                assertThat(extract(alice, id.toString(), BASIC, token).statusCode()).isEqualTo(422);
            } finally {
                Files.write(original, bytes);
            }
        }
    }

    private HttpResponse<String> extract(HttpClient client, String id, String authorization, JsonNode token)
            throws Exception {
        var request = HttpRequest.newBuilder(url("/api/v1/documents/" + id + "/extract-text"))
                .timeout(Duration.ofSeconds(10)).POST(HttpRequest.BodyPublishers.noBody());
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        if (token != null) {
            request.header(token.path("headerName").asString(), token.path("token").asString());
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static byte[] extractionPdf(String text, int pages, boolean imageOnly) throws IOException {
        try (var document = new PDDocument(); var output = new ByteArrayOutputStream()) {
            for (int index = 0; index < pages; index++) {
                var page = new PDPage();
                document.addPage(page);
                try (var content = new PDPageContentStream(document, page)) {
                    if (imageOnly) {
                        var image = new BufferedImage(32, 32, BufferedImage.TYPE_BYTE_GRAY);
                        image.setRGB(10, 10, 0xffffff);
                        content.drawImage(LosslessFactory.createFromImage(document, image), 30, 700, 100, 100);
                    } else {
                        content.beginText();
                        content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 9);
                        content.newLineAtOffset(30, 740);
                        content.showText(text);
                        content.endText();
                    }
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
                + filename + "\"\r\nContent-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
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
            return paths.filter(Files::isRegularFile).count();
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
