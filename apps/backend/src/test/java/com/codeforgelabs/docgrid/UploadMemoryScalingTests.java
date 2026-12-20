package com.codeforgelabs.docgrid;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.tools.attach.VirtualMachine;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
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
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.management.remote.JMXConnectorFactory;
import javax.management.remote.JMXServiceURL;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.json.JsonMapper;

class UploadMemoryScalingTests {

    private static final String USER = "memory-fixture";
    private static final String PASSWORD = "local-memory-fixture";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final long MIB = 1024L * 1024L;

    @TempDir
    Path temp;

    @Test
    @Timeout(360)
    void measuresUploadMemoryScaling() throws Exception {

        try (var postgres = PostgreSqlMigrationTests.newPostgres()) {

            postgres.start();

            Path storage = temp.resolve("objects");
            Files.createDirectories(storage);

            int port = freePort();

            Process server = launch(
                    postgres.getJdbcUrl(),
                    postgres.getUsername(),
                    postgres.getPassword(),
                    storage,
                    port,
                    "memory-server",
                    false);

            try {

                awaitHealthy(server, port);

                String connectorAddress;
                var vm = VirtualMachine.attach(Long.toString(server.pid()));

                try {
                    connectorAddress = vm.startLocalManagementAgent();
                } finally {
                    vm.detach();
                }

                try (var connector = JMXConnectorFactory.connect(
                             new JMXServiceURL(connectorAddress));
                     var http = client()) {

                    var memory = ManagementFactory.newPlatformMXBeanProxy(
                            connector.getMBeanServerConnection(),
                            ManagementFactory.MEMORY_MXBEAN_NAME,
                            MemoryMXBean.class);

                    int[] sizes = {1, 10, 25, 49};
                    Path[] files = new Path[sizes.length];

                    for (int i = 0; i < sizes.length; i++) {
                        files[i] = createPdf(sizes[i]);
                    }

                    // Warm up application paths before measuring.
                    measure(http, port, memory, files[0], 0);

                    for (int repetition = 1; repetition <= 3; repetition++) {

                        // Rotate size order to reduce order effects.
                        for (int i = 0; i < sizes.length; i++) {
                            int index = (i + repetition - 1) % sizes.length;

                            measure(
                                    http,
                                    port,
                                    memory,
                                    files[index],
                                    repetition);
                        }
                    }

                    assertThat(server.isAlive()).isTrue();

                    System.out.println(
                            "RESULT=MEMORY_SCALING_MEASUREMENTS_COMPLETE");
                }

            } finally {
                stop(server);
            }
        }
    }

    private void measure(
            HttpClient http,
            int port,
            MemoryMXBean memory,
            Path file,
            int repetition) throws Exception {

        long fileSize = Files.size(file);

        // Prepare request and authenticate before the heap baseline.
        var request = uploadRequest(http, port, file);
        String expectedDigest = sha256(file);

        memory.gc();

        long baseline = memory.getHeapMemoryUsage().getUsed();
        long peak = baseline;
        int samples = 0;

        long started = System.nanoTime();

        var pending = http.sendAsync(
                request,
                HttpResponse.BodyHandlers.ofString());

        do {
            peak = Math.max(
                    peak,
                    memory.getHeapMemoryUsage().getUsed());

            samples++;

            Thread.sleep(5);
        } while (!pending.isDone());

        var response = pending.get(60, TimeUnit.SECONDS);

        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(
                System.nanoTime() - started);

        peak = Math.max(
                peak,
                memory.getHeapMemoryUsage().getUsed());

        assertThat(response.statusCode())
                .as(response.body())
                .isEqualTo(201);

        var metadata = JSON.readTree(response.body());

        assertThat(metadata.path("sizeBytes").asLong())
                .isEqualTo(fileSize);

        assertThat(metadata.path("sha256").asString())
                .isEqualTo(expectedDigest);

        memory.gc();

        long retained = memory.getHeapMemoryUsage().getUsed();

        System.out.printf(
                java.util.Locale.ROOT,
                "MEMORY repetition=%d fileMiB=%.3f baselineMiB=%.3f "
                        + "peakMiB=%.3f deltaMiB=%.3f "
                        + "postGcMiB=%.3f samples=%d elapsedMs=%d%n",
                repetition,
                fileSize / (double) MIB,
                baseline / (double) MIB,
                peak / (double) MIB,
                (peak - baseline) / (double) MIB,
                retained / (double) MIB,
                samples,
                elapsedMs);
    }

    private Path createPdf(int sizeMiB) throws Exception {

        Path target = temp.resolve(
                "memory-" + sizeMiB + ".pdf");

        try (var document = new PDDocument()) {

            var page = new PDPage();
            document.addPage(page);

            var stream = new PDStream(document);

            // A fixed-complexity PDF with a varying uncompressed stream.
            // Each line is a valid PDF comment.
            byte[] block = new byte[8192];

            java.util.Arrays.fill(block, (byte) 'x');

            for (int i = 0; i < block.length; i += 64) {
                block[i] = '%';
                block[i + 63] = '\n';
            }

            try (var output = stream.createOutputStream()) {

                for (long remaining = sizeMiB * MIB;
                     remaining > 0;
                     remaining -= block.length) {

                    output.write(
                            block,
                            0,
                            (int) Math.min(remaining, block.length));
                }
            }

            page.setContents(stream);
            document.save(target.toFile());
        }

        assertThat(Files.size(target))
                .isLessThan(50 * MIB);

        return target;
    }

    private static String sha256(Path file) throws Exception {

        var digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[64 * 1024];

        try (var input = Files.newInputStream(file)) {

            int read;

            while ((read = input.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        }

        return HexFormat.of().formatHex(digest.digest());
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
                java, "-Xms256m", "-Xmx256m", "-jar", jar.toString(),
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
            HttpClient http, int port, Path file)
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
                .timeout(Duration.ofSeconds(60))
                .POST(HttpRequest.BodyPublishers.concat(
                        HttpRequest.BodyPublishers.ofByteArray(prefix),
                        HttpRequest.BodyPublishers.ofFile(file),
                        HttpRequest.BodyPublishers.ofByteArray(suffix)))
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
