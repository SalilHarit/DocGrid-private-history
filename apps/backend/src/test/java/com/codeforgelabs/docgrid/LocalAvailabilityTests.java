package com.codeforgelabs.docgrid;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Ports;
import jakarta.servlet.MultipartConfigElement;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

@ActiveProfiles("dev")
@Import(LocalAvailabilityTests.ContainerConfiguration.class)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS,
        properties = {
            "DOCGRID_DB_RUNTIME_PASSWORD=test",
            "DOCGRID_DB_MIGRATION_PASSWORD=test",
            "spring.security.user.name=local-observer",
            "spring.security.user.password=local-health-fixture"
        })
class LocalAvailabilityTests {

    private static final String READINESS = "/actuator/health/readiness";
    private static final String LIVENESS = "/actuator/health/liveness";
    private static final String METRICS = "/actuator/metrics";

    private final int port;
    private final PostgreSQLContainer postgres;
    private final JsonMapper json = new JsonMapper();

    @Autowired
    LocalAvailabilityTests(@LocalServerPort int port, PostgreSQLContainer postgres) {
        this.port = port;
        this.postgres = postgres;
    }

    @Test
    void boundsAndSpoolsDevMultipartRequests(@Autowired MultipartConfigElement multipart) {
        long mebibyte = 1024L * 1024;
        assertThat(multipart.getMaxFileSize()).isEqualTo(50 * mebibyte);
        assertThat(multipart.getMaxRequestSize()).isEqualTo(51 * mebibyte);
        assertThat(multipart.getFileSizeThreshold()).isZero();
    }

    @Test
    @Timeout(90)
    void losesReadinessDuringPostgresOutageAndRecoversWithoutAppRestart() throws Exception {
        try (HttpClient client = newClient()) {
            assertHealth(awaitReadiness(client, 200), 200, "UP");

            var docker = DockerClientFactory.instance().client();
            String containerId = postgres.getContainerId();
            docker.stopContainerCmd(containerId).withTimeout(5).exec();
            try {
                assertHealth(awaitReadiness(client, 503), 503, "DOWN");
                assertHealth(get(client, LIVENESS, null), 200, "UP");
            } finally {
                docker.startContainerCmd(containerId).exec();
            }

            assertHealth(awaitReadiness(client, 200), 200, "UP");
        }
    }

    @Test
    @Timeout(30)
    void exposesApplicationMetricsToAuthenticatedLocalRequests() throws Exception {
        try (HttpClient client = newClient()) {
            assertHealth(get(client, LIVENESS, null), 200, "UP");
            assertThat(get(client, METRICS, null).statusCode()).isEqualTo(401);

            String credentials = Base64.getEncoder().encodeToString(
                    "local-observer:local-health-fixture".getBytes(StandardCharsets.UTF_8));
            HttpResponse<String> response = get(client, METRICS, "Basic " + credentials);
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(json.readTree(response.body()).path("names").valueStream()
                    .map(name -> name.asString()).toList())
                    .contains("jvm.memory.used", "http.server.requests", "hikaricp.connections.max");
        }
    }

    private HttpResponse<String> awaitReadiness(HttpClient client, int expectedStatus)
            throws IOException, InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(25).toNanos();
        HttpResponse<String> response = get(client, READINESS, null);
        while (response.statusCode() != expectedStatus && System.nanoTime() < deadline) {
            Thread.sleep(250);
            response = get(client, READINESS, null);
        }
        return response;
    }

    private void assertHealth(HttpResponse<String> response, int statusCode, String status) {
        assertThat(response.statusCode()).as("health response: %s", response.body()).isEqualTo(statusCode);
        assertThat(json.readTree(response.body()).path("status").asString()).isEqualTo(status);
    }

    private HttpResponse<String> get(HttpClient client, String path, String authorization)
            throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Accept", "application/json")
                .timeout(Duration.ofSeconds(10));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return client.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpClient newClient() {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ContainerConfiguration {

        @Bean
        @ServiceConnection
        PostgreSQLContainer postgres() throws IOException {
            // Keep the JDBC address stable when Docker stops and starts the test container.
            int port;
            try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
                port = socket.getLocalPort();
            }
            return PostgreSqlMigrationTests.newPostgres().withCreateContainerCmdModifier(command -> {
                var bindings = new Ports(ExposedPort.tcp(5432), Ports.Binding.bindIpAndPort("127.0.0.1", port));
                command.getHostConfig().withPortBindings(bindings);
            });
        }
    }
}
