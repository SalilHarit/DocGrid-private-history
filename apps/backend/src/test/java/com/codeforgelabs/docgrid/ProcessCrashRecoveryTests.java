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

    /**
     * Verifies registration ordering and registered staging recovery.
     * Legacy unregistered artifacts must remain untouched.
     */
    @Test
    @Timeout(value = 240)
    void registrationPrecedesStagingAndRegisteredCrashArtifactsAreRecovered()
            throws Exception {

        try (var postgres = PostgreSqlMigrationTests.newPostgres()) {

            postgres.start();

            String jdbcUrl = postgres.getJdbcUrl();
            String dbUser = postgres.getUsername();
            String dbPassword = postgres.getPassword();

            Path storage = temp.resolve("staging-objects");
            Files.createDirectories(storage);

            Process first = null;
            Process restarted = null;

            try (Connection db = DriverManager.getConnection(
                    jdbcUrl, dbUser, dbPassword)) {

                int port = freePort();

                first = launch(
                        jdbcUrl, dbUser, dbPassword,
                        storage, port, "staging-first", false);

                awaitHealthy(first, port);

                byte[] bytes = pdf();



                try (Connection blocker = DriverManager.getConnection(
                        jdbcUrl, dbUser, dbPassword);
                     var http = client()) {

                    blocker.setAutoCommit(false);

                    long blockerPid = number(
                            blocker, "SELECT pg_backend_pid()");

                    try (var statement = blocker.createStatement()) {
                        statement.execute("""
                                LOCK TABLE docgrid.upload_attempt
                                IN SHARE MODE
                                """);
                    }

                    var pending = http.sendAsync(
                            uploadRequest(http, port, bytes),
                            HttpResponse.BodyHandlers.ofString());

                    try {
                        long deadline = System.nanoTime()
                                + Duration.ofSeconds(15).toNanos();

                        long waiter = 0;

                        String waiterQuery = """
                                SELECT COALESCE(min(pid), 0)
                                FROM pg_locks
                                WHERE relation =
                                    'docgrid.upload_attempt'::regclass
                                  AND mode = 'RowExclusiveLock'
                                  AND NOT granted
                                  AND %d = ANY(pg_blocking_pids(pid))
                                """.formatted(blockerPid);

                        while (System.nanoTime() < deadline) {

                            assertThat(pending.isDone())
                                    .as("Upload still blocked")
                                    .isFalse();

                            waiter = number(db, waiterQuery);

                            if (waiter != 0) {
                                break;
                            }

                            Thread.sleep(20);
                        }

                        assertThat(waiter)
                                .as("Blocked registration INSERT")
                                .isPositive();

                        try (var paths = Files.list(storage)) {

                            var stagedFiles = paths
                                    .filter(path ->
                                            path.getFileName().toString()
                                                    .startsWith(".upload-"))
                                    .filter(path ->
                                            path.getFileName().toString()
                                                    .endsWith(".part"))
                                    .toList();

                            assertThat(stagedFiles).isEmpty();
                        }


                        assertThat(number(db, """
                                SELECT count(*)
                                FROM docgrid.upload_attempt
                                """)).isZero();

                        stop(first);

                        // Prevent a disconnected backend from completing
                        // the queued INSERT after the barrier is released.
                        String sessionQuery =
                                "SELECT count(*) FROM pg_stat_activity"
                                + " WHERE pid = " + waiter;

                        if (number(db, sessionQuery) != 0) {

                            try (var statement = db.createStatement()) {
                                statement.execute(
                                        "SELECT pg_terminate_backend("
                                        + waiter + ")");
                            }

                            await(Duration.ofSeconds(10),
                                    () -> number(db, sessionQuery) == 0);
                        }

                    } finally {
                        pending.cancel(true);
                        stop(first);
                        blocker.rollback();
                    }
                }

                assertThat(number(db, """
                        SELECT count(*) FROM docgrid.upload_attempt
                        """)).isZero();

                assertNoMetadata(db);


                // Positive control: a registered expired attempt
                // that the scheduled recovery worker must reclaim.
                UUID controlAttempt = UUID.randomUUID();
                UUID controlObject = UUID.randomUUID();

                String controlKey =
                        controlObject + "/original.pdf";

                Path controlStaged = storage.resolve(
                        ".upload-" + controlObject + ".part");

                Path legacy = storage.resolve(
                        ".upload-legacy-fixture.part");

                Files.write(legacy, bytes);

                try (var insert = db.prepareStatement("""
                        INSERT INTO docgrid.upload_attempt (
                            id, object_id, storage_key, state,
                            claim_token, lease_expires_at
                        )
                        VALUES (
                            ?, ?, ?, 'STAGING', 1,
                            clock_timestamp() + interval '5 minutes'
                        )
                        """)) {

                    insert.setObject(1, controlAttempt);
                    insert.setObject(2, controlObject);
                    insert.setString(3, controlKey);

                    assertThat(insert.executeUpdate()).isEqualTo(1);
                }

                // Independently terminate a registered staging writer
                // after the first write and before stream completion.
                Path signal = temp.resolve("registered-stage-blocked");

                Process writer = launchStagingProbe(
                        storage, controlObject, signal);

                try {
                    await(Duration.ofSeconds(10), () ->
                            Files.exists(signal) || !writer.isAlive());

                    assertThat(signal)
                            .as(Files.readString(
                                    temp.resolve("staging-probe.log")))
                            .exists();

                    assertThat(writer.isAlive()).isTrue();

                    assertThat(Files.readString(controlStaged))
                            .isEqualTo("registered-staging-fixture");

                } finally {
                    stop(writer);
                }

                assertThat(controlStaged).exists();

                try (var expire = db.prepareStatement("""
                        UPDATE docgrid.upload_attempt
                        SET lease_expires_at =
                            clock_timestamp() - interval '1 second'
                        WHERE id = ?
                          AND state = 'STAGING'
                        """)) {

                    expire.setObject(1, controlAttempt);

                    assertThat(expire.executeUpdate()).isEqualTo(1);
                }

                int restartPort = freePort();

                restarted = launch(
                        jdbcUrl, dbUser, dbPassword,
                        storage, restartPort,
                        "staging-restarted", true);

                awaitHealthy(restarted, restartPort);

                String stateQuery =
                        "SELECT state FROM docgrid.upload_attempt"
                        + " WHERE id = '" + controlAttempt + "'";

                await(Duration.ofSeconds(20),
                        () -> "RECLAIMED".equals(value(db, stateQuery)));

                assertThat(controlStaged).doesNotExist();

                // Recovery derives its targets from durable records.
                // Historical anonymous artifacts require manual review.
                assertThat(Files.readAllBytes(legacy))
                        .isEqualTo(bytes);


                assertThat(number(db, """
                        SELECT count(*) FROM docgrid.upload_attempt
                        """)).isEqualTo(1);

                assertNoMetadata(db);

                System.out.println(
                        "RESULT=REGISTERED_STAGING_CRASH_RECOVERED");

            } finally {
                stop(first);
                stop(restarted);
            }
        }
    }

    private Process launchStagingProbe(
            Path storage, UUID objectId, Path signal)
            throws Exception {

        var locations = new java.util.ArrayList<String>();

        for (Class<?> type : List.of(
                RegisteredStagingProbe.class,
                com.codeforgelabs.docgrid.storage.LocalUploadStorage.class,
                org.slf4j.LoggerFactory.class,
                org.springframework.core.io.Resource.class,
                org.springframework.web.server.ResponseStatusException.class,
                org.springframework.beans.factory.annotation.Value.class,
                org.springframework.context.annotation.Profile.class)) {

            locations.add(Path.of(type.getProtectionDomain()
                    .getCodeSource()
                    .getLocation()
                    .toURI()).toString());
        }

        String classpath = String.join(
                java.io.File.pathSeparator, locations);

        String java = Path.of(
                System.getProperty("java.home"), "bin",
                System.getProperty("os.name").startsWith("Windows")
                        ? "java.exe" : "java").toString();

        return new ProcessBuilder(
                java, "-cp", classpath,
                RegisteredStagingProbe.class.getName(),
                storage.toAbsolutePath().toString(),
                objectId.toString(),
                signal.toAbsolutePath().toString())
                .redirectErrorStream(true)
                .redirectOutput(
                        temp.resolve("staging-probe.log").toFile())
                .start();
    }
    private Process launch(
            String jdbcUrl, String dbUser, String dbPassword,
            Path storage, int port, String label, boolean recovery, boolean... jobs)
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
                "--docgrid.recovery.scheduling.fixed-delay-ms=100",
                "--docgrid.jobs.enabled="
                        + (jobs.length > 0 && jobs[0]),
                "--docgrid.jobs.workers=1",
                "--docgrid.extraction.slots=1",
                "--docgrid.jobs.dispatch-interval=100ms",
                "--docgrid.jobs.recovery-interval=100ms");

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

    @Test
    @Timeout(240)
    void acceptedJobSurvivesJvmTermination() throws Exception {

        try (var postgres = PostgreSqlMigrationTests.newPostgres()) {
            postgres.start();

            Path storage = temp.resolve("job-objects");
            Files.createDirectories(storage);

            int port = freePort();

            String auth = "Basic " + Base64.getEncoder()
                    .encodeToString((USER + ":" + PASSWORD)
                            .getBytes(StandardCharsets.UTF_8));

            String key = UUID.randomUUID().toString();

            Process first = null;
            Process restarted = null;

            try {
                first = launch(
                        postgres.getJdbcUrl(),
                        postgres.getUsername(),
                        postgres.getPassword(),
                        storage, port, "job-first", false);

                awaitHealthy(first, port);

                String version;
                String jobId;

                try (var http = client()) {
                    var upload = http.send(
                            uploadRequest(http, port, pdf()),
                            HttpResponse.BodyHandlers.ofString());

                    assertThat(upload.statusCode()).isEqualTo(201);

                    version = JSON.readTree(upload.body())
                            .path("versionId").asString();

                    var accepted = submitDurableJob(
                            http, port, auth, key, version);

                    assertThat(accepted.statusCode())
                            .as(accepted.body()).isEqualTo(202);

                    jobId = JSON.readTree(accepted.body())
                            .path("id").asString();
                }

                stop(first);

                restarted = launch(
                        postgres.getJdbcUrl(),
                        postgres.getUsername(),
                        postgres.getPassword(),
                        storage, port, "job-restarted", false);

                awaitHealthy(restarted, port);

                try (var http = client()) {
                    var lookup = http.send(
                            HttpRequest.newBuilder(
                                    uri(port, "/api/v1/jobs/" + jobId))
                                    .header("Authorization", auth)
                                    .timeout(Duration.ofSeconds(10))
                                    .GET().build(),
                            HttpResponse.BodyHandlers.ofString());

                    assertThat(lookup.statusCode()).isEqualTo(200);

                    assertThat(JSON.readTree(lookup.body())
                            .path("state").asString())
                            .isEqualTo("QUEUED");

                    var replay = submitDurableJob(
                            http, port, auth, key, version);

                    assertThat(replay.statusCode()).isEqualTo(202);

                    assertThat(JSON.readTree(replay.body())
                            .path("id").asString())
                            .isEqualTo(jobId);
                }

                try (var db = DriverManager.getConnection(
                        postgres.getJdbcUrl(),
                        postgres.getUsername(),
                        postgres.getPassword())) {

                    assertThat(number(db,
                            "SELECT count(*) FROM docgrid.processing_job"))
                            .isEqualTo(1L);

                    assertThat(number(db,
                            "SELECT count(*) FROM docgrid.idempotency_record"))
                            .isEqualTo(1L);
                }

            } finally {
                stop(first);
                stop(restarted);
            }
        }
    }

    @Test
    @Timeout(300)
    void activeJobSurvivesCrashBeforeCompletionCommit()
            throws Exception {

        try (var postgres = PostgreSqlMigrationTests.newPostgres()) {

            postgres.start();

            String jdbcUrl = postgres.getJdbcUrl();
            String dbUser = postgres.getUsername();
            String dbPassword = postgres.getPassword();

            Path storage = temp.resolve("active-job-objects");

            Files.createDirectories(storage);

            int port = freePort();

            String auth = "Basic " + Base64.getEncoder()
                    .encodeToString((USER + ":" + PASSWORD)
                            .getBytes(StandardCharsets.UTF_8));

            String key = UUID.randomUUID().toString();

            Process first = null;
            Process restarted = null;

            try (var db = DriverManager.getConnection(
                    jdbcUrl, dbUser, dbPassword)) {

                first = launch(
                        jdbcUrl, dbUser, dbPassword,
                        storage, port,
                        "active-job-first", false, true);

                awaitHealthy(first, port);

                assertThat(value(db,
                        "SELECT current_database()"))
                        .isEqualTo("docgrid_test");

                // Test-only synchronization barrier.
                // Installed exclusively in this disposable database.

                try (var statement = db.createStatement()) {

                    statement.execute("""
                            CREATE FUNCTION docgrid.block_job_completion()
                            RETURNS trigger
                            LANGUAGE plpgsql
                            AS $$
                            BEGIN
                                IF NEW.state = 'SUCCEEDED' THEN
                                    PERFORM pg_advisory_xact_lock(
                                        8100112026::bigint);
                                END IF;
                                RETURN NEW;
                            END;
                            $$
                            """);

                    statement.execute("""
                            CREATE TRIGGER block_job_completion
                            BEFORE UPDATE ON docgrid.processing_job
                            FOR EACH ROW
                            EXECUTE FUNCTION
                                docgrid.block_job_completion()
                            """);
                }

                String version;
                String jobId;
                String firstToken;

                byte[] originalBytes = pdf();

                try (var blocker = DriverManager.getConnection(
                        jdbcUrl, dbUser, dbPassword)) {

                    blocker.setAutoCommit(false);

                    try (var statement = blocker.createStatement()) {

                        statement.execute("""
                                SELECT pg_advisory_xact_lock(
                                    8100112026::bigint)
                                """);
                    }

                    try (var http = client()) {

                        var upload = http.send(
                                uploadRequest(
                                        http, port, originalBytes),
                                HttpResponse.BodyHandlers.ofString());

                        assertThat(upload.statusCode())
                                .as(upload.body())
                                .isEqualTo(201);

                        version = JSON.readTree(upload.body())
                                .path("versionId").asString();

                        var accepted = submitDurableJob(
                                http, port, auth, key, version);

                        assertThat(accepted.statusCode())
                                .as(accepted.body())
                                .isEqualTo(202);

                        jobId = UUID.fromString(
                                JSON.readTree(accepted.body())
                                        .path("id").asString())
                                .toString();
                    }

                    String jobWhere =
                            " WHERE id = '" + jobId + "'";

                    // Wait for the real completion transaction
                    // to block on the test advisory lock.

                    await(Duration.ofSeconds(30), () ->
                            number(db, """
                                    SELECT count(*)
                                    FROM pg_locks
                                    WHERE locktype = 'advisory'
                                      AND NOT granted
                                      AND classid = 1
                                      AND objid = 3805144730
                                      AND objsubid = 1
                                    """) == 1L);

                    assertThat(value(db,
                            "SELECT state FROM docgrid.processing_job"
                                    + jobWhere))
                            .isEqualTo("RUNNING");

                    assertThat(number(db,
                            "SELECT attempt_count "
                            + "FROM docgrid.processing_job"
                            + jobWhere))
                            .isEqualTo(1L);

                    firstToken = value(db,
                            "SELECT lease_token "
                            + "FROM docgrid.processing_job"
                            + jobWhere);

                    assertThat(firstToken).isNotBlank();

                    assertThat(value(db,
                            "SELECT result_key "
                            + "FROM docgrid.processing_job"
                            + jobWhere))
                            .isNull();

                    assertThat(value(db,
                            "SELECT outcome FROM docgrid.job_attempt "
                            + "WHERE id = '" + firstToken + "'"))
                            .isEqualTo("RUNNING");

                    Path abandonedResult = storage.resolve(
                            "job-results/" + jobId + "/"
                            + firstToken + "/result.json");

                    assertThat(abandonedResult)
                            .isRegularFile();

                    System.out.println(
                            "CRASH_BOUNDARY job=" + jobId
                            + " token=" + firstToken
                            + " state=RUNNING"
                            + " resultPublished=true"
                            + " completionCommitted=false");

                    assertThat(first.isAlive()).isTrue();

                    long firstPid = first.pid();

                    stop(first);

                    assertThat(first.isAlive()).isFalse();

                    // Confirm the blocked database transaction
                    // has disappeared before releasing the lock.

                    await(Duration.ofSeconds(15), () ->
                            number(db, """
                                    SELECT count(*)
                                    FROM pg_locks
                                    WHERE locktype = 'advisory'
                                      AND NOT granted
                                      AND classid = 1
                                      AND objid = 3805144730
                                      AND objsubid = 1
                                    """) == 0L);

                    assertThat(value(db,
                            "SELECT state FROM docgrid.processing_job"
                                    + jobWhere))
                            .isEqualTo("RUNNING");

                    assertThat(value(db,
                            "SELECT result_key "
                            + "FROM docgrid.processing_job"
                            + jobWhere))
                            .isNull();

                    blocker.rollback();

                    System.out.println(
                            "JVM_TERMINATED pid=" + firstPid
                            + " durableJob=" + jobId
                            + " completionRolledBack=true");
                }

                // Remove the test barrier before restarting.
                // No job state or lease timestamp is modified.

                try (var statement = db.createStatement()) {

                    statement.execute("""
                            DROP TRIGGER block_job_completion
                            ON docgrid.processing_job
                            """);

                    statement.execute("""
                            DROP FUNCTION
                                docgrid.block_job_completion()
                            """);
                }

                String jobWhere =
                        " WHERE id = '" + jobId + "'";

                String originalKey = value(db, """
                        SELECT o.storage_key
                        FROM docgrid.document_version v
                        JOIN docgrid.stored_object o
                          ON o.id = v.object_id
                        WHERE v.id = '%s'
                        """.formatted(version));

                Path original = storage.resolve(originalKey);

                assertThat(Files.readAllBytes(original))
                        .isEqualTo(originalBytes);

                long recoveryStart = System.nanoTime();

                restarted = launch(
                        jdbcUrl, dbUser, dbPassword,
                        storage, port,
                        "active-job-restarted", false, true);

                awaitHealthy(restarted, port);

                // Natural lease expiration.
                // The original lease is never artificially shortened.

                await(Duration.ofSeconds(100), () ->
                        "SUCCEEDED".equals(value(db,
                                "SELECT state "
                                + "FROM docgrid.processing_job"
                                + jobWhere)));

                long recoveryMillis =
                        TimeUnit.NANOSECONDS.toMillis(
                                System.nanoTime() - recoveryStart);

                assertThat(number(db,
                        "SELECT attempt_count "
                        + "FROM docgrid.processing_job"
                        + jobWhere))
                        .isEqualTo(2L);

                assertThat(value(db,
                        "SELECT outcome FROM docgrid.job_attempt "
                        + "WHERE id = '" + firstToken + "'"))
                        .isEqualTo("EXPIRED");

                String replacementToken = value(db,
                        "SELECT id FROM docgrid.job_attempt "
                        + "WHERE job_id = '" + jobId + "' "
                        + "AND attempt_no = 2 "
                        + "AND outcome = 'SUCCEEDED'");

                assertThat(replacementToken)
                        .isNotEqualTo(firstToken);

                String resultKey = value(db,
                        "SELECT result_key "
                        + "FROM docgrid.processing_job"
                        + jobWhere);

                assertThat(resultKey).isEqualTo(
                        "job-results/" + jobId + "/"
                        + replacementToken + "/result.json");

                Path result = storage.resolve(resultKey);

                assertThat(result).isRegularFile();

                var envelope = JSON.readTree(
                        Files.readString(result));

                assertThat(envelope.path("jobId").asString())
                        .isEqualTo(jobId);

                assertThat(envelope.path("leaseToken").asString())
                        .isEqualTo(replacementToken);

                // Existing pdf() fixture contains a blank page.

                assertThat(envelope.path("outcome").asString())
                        .isEqualTo("OCR_REQUIRED");

                assertThat(value(db,
                        "SELECT lease_token "
                        + "FROM docgrid.processing_job"
                        + jobWhere))
                        .isNull();

                assertThat(value(db,
                        "SELECT lease_until "
                        + "FROM docgrid.processing_job"
                        + jobWhere))
                        .isNull();

                assertThat(Files.readAllBytes(original))
                        .isEqualTo(originalBytes);

                try (var http = client()) {

                    var replay = submitDurableJob(
                            http, port, auth, key, version);

                    assertThat(replay.statusCode())
                            .isEqualTo(202);

                    assertThat(JSON.readTree(replay.body())
                            .path("id").asString())
                            .isEqualTo(jobId);
                }

                assertThat(number(db,
                        "SELECT count(*) "
                        + "FROM docgrid.processing_job"))
                        .isEqualTo(1L);

                assertThat(number(db,
                        "SELECT count(*) "
                        + "FROM docgrid.idempotency_record"))
                        .isEqualTo(1L);

                assertThat(number(db,
                        "SELECT count(*) "
                        + "FROM docgrid.job_attempt"))
                        .isEqualTo(2L);

                System.out.println(
                        "JVM_CRASH_RECOVERY job=" + jobId
                        + " firstAttempt=EXPIRED"
                        + " secondAttempt=SUCCEEDED"
                        + " attempts=2"
                        + " recoveryMillis=" + recoveryMillis
                        + " originalPreserved=true"
                        + " replaySameJob=true");

                System.out.println(
                        "CRASH_RESULT_AUTHORITY oldToken="
                        + firstToken
                        + " newToken=" + replacementToken
                        + " authoritativeResult=" + resultKey);

            } finally {

                stop(first);
                stop(restarted);
            }
        }
    }

    private static HttpResponse<String> submitDurableJob(
            HttpClient http, int port, String auth,
            String key, String version) throws Exception {

        var csrfResponse = http.send(
                HttpRequest.newBuilder(uri(port, "/api/v1/csrf"))
                        .header("Authorization", auth)
                        .timeout(Duration.ofSeconds(10))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(csrfResponse.statusCode()).isEqualTo(200);

        var csrf = JSON.readTree(csrfResponse.body());

        String body = """
                {"versionId":"%s","type":"EXTRACT_TEXT"}
                """.formatted(version);

        return http.send(
                HttpRequest.newBuilder(uri(port, "/api/v1/jobs"))
                        .header("Authorization", auth)
                        .header("Content-Type", "application/json")
                        .header("Idempotency-Key", key)
                        .header(csrf.path("headerName").asString(),
                                csrf.path("token").asString())
                        .timeout(Duration.ofSeconds(15))
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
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

/**
 * Test-only independent staging writer. The parent fixture registers
 * the durable attempt before launching this process.
 */
class RegisteredStagingProbe {

    public static void main(String[] args) throws Exception {

        Path storage = Path.of(args[0]);
        UUID objectId = UUID.fromString(args[1]);
        Path signal = Path.of(args[2]);

        var files =
                new com.codeforgelabs.docgrid.storage.LocalUploadStorage(
                        storage.toString());

        var locks =
                new com.codeforgelabs.docgrid.storage.ObjectFileLock(
                        storage);

        byte[] payload = "registered-staging-fixture"
                .getBytes(StandardCharsets.UTF_8);

        try (var ignored = locks.acquire(objectId);
             var input = new java.io.InputStream() {

                 private boolean supplied;

                 @Override
                 public int read() {
                     throw new UnsupportedOperationException();
                 }

                 @Override
                 public int read(byte[] buffer, int offset, int length)
                         throws java.io.IOException {

                     if (!supplied) {
                         supplied = true;
                         System.arraycopy(
                                 payload, 0, buffer, offset, payload.length);

                         return payload.length;
                     }

                     Files.createFile(signal);

                     try {
                         new java.util.concurrent.CountDownLatch(1)
                                 .await();
                     } catch (InterruptedException failure) {
                         Thread.currentThread().interrupt();
                         throw new java.io.IOException(failure);
                     }

                     return -1;
                 }
             };
             var staged = files.stage(input, 1024, objectId)) {
            throw new IllegalStateException(
                    "Staging writer should have been terminated");
        }
    }
}
