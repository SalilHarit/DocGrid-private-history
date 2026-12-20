package com.codeforgelabs.docgrid;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.net.CookieManager;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import com.codeforgelabs.docgrid.identity.LocalDocumentOwner;

import tools.jackson.databind.json.JsonMapper;

class ProcessCrashRecoveryTests {

    private static final String USER = "crash-fixture";
    private static final String PASSWORD = "local-crash-fixture";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path temp;

    @Test
    @Timeout(value = 240)
    void crashDuringMetadataPublicationIsRecoveredAfterRestart()
            throws Exception {

        try (var postgres = PostgreSqlMigrationTests.newPostgres()) {
            postgres.start();

            String jdbcUrl = postgres.getJdbcUrl();
            String dbUser = postgres.getUsername();
            String dbPassword = postgres.getPassword();

            Path storage = temp.resolve("objects");
            Files.createDirectories(storage);

            Process first = null;
            Process restarted = null;

            try (Connection db = DriverManager.getConnection(
                    jdbcUrl, dbUser, dbPassword)) {

                int port = freePort();

                first = launch(
                        jdbcUrl, dbUser, dbPassword,
                        storage, port, "first", false);

                awaitHealthy(first, port);

                byte[] bytes = pdf();

                String digest = HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-256")
                                .digest(bytes));

                String lockIdentity =
                        LocalDocumentOwner.fromUsername(USER)
                                .workspaceId() + ":" + digest;

                UUID attemptId;
                Path original;

                try (Connection blocker = DriverManager.getConnection(
                        jdbcUrl, dbUser, dbPassword)) {

                    blocker.setAutoCommit(false);

                    try (var lock = blocker.prepareStatement("""
                            SELECT pg_advisory_xact_lock(
                                hashtextextended(?, 0)
                            )
                            """)) {

                        lock.setString(1, lockIdentity);
                        lock.execute();
                    }

                    try (var http = client()) {

                        var request = uploadRequest(
                                http, port, bytes);

                        var pending = http.sendAsync(
                                request,
                                HttpResponse.BodyHandlers.ofString());

                        long deadline = System.nanoTime()
                                + Duration.ofSeconds(15).toNanos();

                        boolean killedAtBarrier = false;

                        while (System.nanoTime() < deadline) {

                            if (pending.isDone()) {
                                throw new AssertionError(
                                        "Upload completed before crash barrier");
                            }

                            if (number(db, """
                                    SELECT count(*)
                                    FROM pg_locks
                                    WHERE locktype = 'advisory'
                                      AND NOT granted
                                    """) > 0) {

                                first.destroyForcibly();

                                assertThat(first.waitFor(
                                        10, TimeUnit.SECONDS))
                                        .isTrue();

                                killedAtBarrier = true;
                                break;
                            }

                            Thread.sleep(10);
                        }

                        assertThat(killedAtBarrier)
                                .as("Observed advisory lock waiter")
                                .isTrue();

                        pending.cancel(true);
                    }

                    blocker.rollback();
                }

                await(Duration.ofSeconds(10), () ->
                        number(db, """
                                SELECT count(*)
                                FROM docgrid.upload_attempt
                                WHERE state = 'READY'
                                """) == 1);

                attemptId = UUID.fromString(value(db, """
                        SELECT id
                        FROM docgrid.upload_attempt
                        WHERE state = 'READY'
                        """));

                original = storage.resolve(value(db, """
                        SELECT storage_key
                        FROM docgrid.upload_attempt
                        WHERE state = 'READY'
                        """));

                assertThat(Files.exists(original)).isTrue();
                assertThat(Files.readAllBytes(original))
                        .isEqualTo(bytes);

                assertNoMetadata(db);

                // Accelerate lease expiry in this isolated fixture.
                // This is not an assertion of natural lease timing.
                try (var expire = db.prepareStatement("""
                        UPDATE docgrid.upload_attempt
                        SET lease_expires_at =
                            clock_timestamp() - interval '1 second'
                        WHERE id = ?
                          AND state = 'READY'
                        """)) {

                    expire.setObject(1, attemptId);
                    assertThat(expire.executeUpdate()).isEqualTo(1);
                }

                int restartPort = freePort();

                restarted = launch(
                        jdbcUrl, dbUser, dbPassword,
                        storage, restartPort, "restarted", true);

                awaitHealthy(restarted, restartPort);

                String attemptFilter =
                        " WHERE id = '" + attemptId + "'";

                await(Duration.ofSeconds(20), () ->
                        "RECLAIMED".equals(value(db,
                                "SELECT state FROM docgrid.upload_attempt"
                                        + attemptFilter)));

                assertThat(number(db,
                        "SELECT claim_token FROM docgrid.upload_attempt"
                                + attemptFilter)).isEqualTo(2);

                assertThat(number(db,
                        "SELECT cleanup_attempts FROM docgrid.upload_attempt"
                                + attemptFilter)).isEqualTo(1);

                assertThat(Files.notExists(original)).isTrue();

                assertNoMetadata(db);

                try (var http = client()) {

                    var retry = http.send(
                            uploadRequest(http, restartPort, bytes),
                            HttpResponse.BodyHandlers.ofString());

                    assertThat(retry.statusCode())
                            .as(retry.body())
                            .isEqualTo(201);

                    assertThat(JSON.readTree(retry.body())
                            .path("duplicateDetected").asBoolean())
                            .isFalse();
                }

                assertThat(number(db,
                        "SELECT count(*) FROM docgrid.document"))
                        .isEqualTo(1);

                assertThat(number(db,
                        "SELECT count(*) FROM docgrid.document_version"))
                        .isEqualTo(1);

                assertThat(number(db,
                        "SELECT count(*) FROM docgrid.stored_object"))
                        .isEqualTo(1);

                System.out.println(
                        "RESULT=PROCESS_CRASH_RECOVERY_VERIFIED");

            } finally {
                stop(first);
                stop(restarted);
            }
        }
    }

    private Process launch(
            String jdbcUrl, String dbUser, String dbPassword,
            Path storage, int port, String label, boolean recovery)
            throws Exception {

        Path jar = Path.of(
                System.getProperty("docgrid.test.bootJar"))
                .toAbsolutePath();

        assertThat(jar).exists();

        String java = Path.of(
                System.getProperty("java.home"), "bin",
                System.getProperty("os.name").startsWith("Windows")
                        ? "java.exe" : "java").toString();

        var builder = new ProcessBuilder(
                java, "-jar", jar.toString(),
                "--spring.profiles.active=dev",
                "--server.address=127.0.0.1",
                "--server.port=" + port,
                "--spring.datasource.url=" + jdbcUrl,
                "--spring.datasource.username=" + dbUser,
                "--spring.flyway.url=" + jdbcUrl,
                "--spring.flyway.user=" + dbUser,
                "--spring.security.user.name=" + USER,
                "--docgrid.storage.root=" + storage.toAbsolutePath(),
                "--docgrid.recovery.scheduling.enabled=" + recovery,
                "--docgrid.recovery.scheduling.initial-delay-ms=100",
                "--docgrid.recovery.scheduling.fixed-delay-ms=100");

        builder.environment().put(
                "DOCGRID_DB_RUNTIME_PASSWORD", dbPassword);
        builder.environment().put(
                "DOCGRID_DB_MIGRATION_PASSWORD", dbPassword);
        builder.environment().put(
                "DOCGRID_DEV_PASSWORD", PASSWORD);

        builder.redirectErrorStream(true);
        builder.redirectOutput(
                temp.resolve(label + ".log").toFile());

        return builder.start();
    }

    private static void awaitHealthy(Process process, int port)
            throws Exception {

        try (var http = client()) {

            await(Duration.ofSeconds(60), () -> {

                if (!process.isAlive()) {
                    throw new AssertionError(
                            "Child JVM exited during startup");
                }

                try {
                    var request = HttpRequest.newBuilder(
                            uri(port, "/actuator/health"))
                            .timeout(Duration.ofSeconds(2))
                            .GET().build();

                    var response = http.send(
                            request,
                            HttpResponse.BodyHandlers.ofString());

                    return response.statusCode() == 200
                            && "UP".equals(JSON.readTree(response.body())
                                    .path("status").asString());

                } catch (Exception unavailable) {
                    return false;
                }
            });
        }
    }

    private static HttpRequest uploadRequest(
            HttpClient http, int port, byte[] bytes)
            throws Exception {

        String auth = "Basic " + Base64.getEncoder()
                .encodeToString((USER + ":" + PASSWORD)
                        .getBytes(StandardCharsets.UTF_8));

        var csrfResponse = http.send(
                HttpRequest.newBuilder(uri(port, "/api/v1/csrf"))
                        .header("Authorization", auth)
                        .timeout(Duration.ofSeconds(10))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(csrfResponse.statusCode()).isEqualTo(200);

        var csrf = JSON.readTree(csrfResponse.body());

        String boundary = "docgrid-crash-fixture";

        byte[] prefix = (
                "--" + boundary
                + "\r\nContent-Disposition: form-data;"
                + " name=\"file\"; filename=\"crash.pdf\""
                + "\r\nContent-Type: application/pdf\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII);

        byte[] suffix = ("\r\n--" + boundary + "--\r\n")
                .getBytes(StandardCharsets.US_ASCII);

        return HttpRequest.newBuilder(
                uri(port, "/api/v1/documents"))
                .header("Authorization", auth)
                .header(csrf.path("headerName").asString(),
                        csrf.path("token").asString())
                .header("Content-Type",
                        "multipart/form-data; boundary=" + boundary)
                .timeout(Duration.ofSeconds(20))
                .POST(HttpRequest.BodyPublishers.ofByteArrays(
                        List.of(prefix, bytes, suffix)))
                .build();
    }

    private static HttpClient client() {
        return HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(2))
                .build();
    }

    private static URI uri(int port, String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private static int freePort() throws Exception {
        try (var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static byte[] pdf() throws Exception {
        try (var document = new PDDocument();
             var output = new ByteArrayOutputStream()) {

            document.addPage(new PDPage());
            document.save(output);
            return output.toByteArray();
        }
    }

    private static void assertNoMetadata(Connection db) {
        for (String table : List.of(
                "document", "document_version", "stored_object")) {

            assertThat(number(db,
                    "SELECT count(*) FROM docgrid." + table))
                    .as(table)
                    .isZero();
        }
    }

    private static long number(Connection db, String sql) {
        return Long.parseLong(value(db, sql));
    }

    private static String value(Connection db, String sql) {
        try (var statement = db.createStatement();
             var rows = statement.executeQuery(sql)) {

            if (!rows.next()) {
                throw new AssertionError("No result: " + sql);
            }

            return rows.getString(1);

        } catch (java.sql.SQLException failure) {
            throw new IllegalStateException(sql, failure);
        }
    }

    private static void await(
            Duration timeout, BooleanSupplier condition)
            throws InterruptedException {

        long deadline = System.nanoTime() + timeout.toNanos();

        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }

            Thread.sleep(50);
        }

        throw new AssertionError(
                "Condition not satisfied within " + timeout);
    }

    private static void stop(Process process) throws Exception {
        if (process != null && process.isAlive()) {
            process.destroyForcibly();

            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException(
                        "Child JVM could not be stopped");
            }
        }
    }
}