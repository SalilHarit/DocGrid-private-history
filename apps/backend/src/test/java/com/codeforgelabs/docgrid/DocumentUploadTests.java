package com.codeforgelabs.docgrid;

import static org.assertj.core.api.Assertions.assertThat;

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
            "spring.servlet.multipart.max-file-size=1MB",
            "spring.servlet.multipart.max-request-size=2MB"
        })
class DocumentUploadTests {
    private static final String BASIC = "Basic " + Base64.getEncoder().encodeToString(
            "upload-fixture:local-upload-fixture".getBytes(StandardCharsets.UTF_8));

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

    private static HttpClient client() {
        return HttpClient.newBuilder().cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private JsonNode csrf(HttpClient client) throws Exception {
        var request = HttpRequest.newBuilder(url("/api/v1/csrf"))
                .header("Authorization", BASIC).timeout(Duration.ofSeconds(10)).GET().build();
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
            document.addPage(new PDPage());
            document.save(bytes);
            return bytes.toByteArray();
        }
    }
}
