package com.codeforgelabs.docgrid;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.ZoneId;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.json.JsonMapper;

@ActiveProfiles("test")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS)
class DocGridApplicationTests {

    private final int port;
    private final ApplicationContext context;

    @Autowired
    DocGridApplicationTests(@LocalServerPort int port, ApplicationContext context) {
        this.port = port;
        this.context = context;
    }

    @Test
    void servesHealthOnLoopback() throws IOException, InterruptedException {
        HttpResponse<String> response = get("/actuator/health");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(new JsonMapper().readTree(response.body()).path("status").asString()).isEqualTo("UP");
    }

    @Test
    void rejectsAnonymousRequestsOutsideHealth() throws IOException, InterruptedException {
        HttpResponse<String> response = get("/api/v1/documents");

        assertThat(response.statusCode()).isEqualTo(401);
    }

    @Test
    void startsWithoutConnectingToADevelopmentDatabase() {
        assertThat(context.getBeansOfType(DataSource.class)).isEmpty();
    }

    @Test
    void usesUtcAtStartup() {
        assertThat(ZoneId.systemDefault()).isEqualTo(ZoneId.of("UTC"));
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Accept", "application/json")
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();

        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }
}
