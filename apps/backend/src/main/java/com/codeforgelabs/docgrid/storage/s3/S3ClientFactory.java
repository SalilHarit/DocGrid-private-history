package com.codeforgelabs.docgrid.storage.s3;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import tools.jackson.databind.json.JsonMapper;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;

public final class S3ClientFactory {
    private S3ClientFactory() {}

    public static S3Client create(S3StorageProperties properties, String role) throws IOException {
        if (!java.util.Set.of("api", "worker", "recovery").contains(role)) {
            throw new IllegalArgumentException("Invalid storage role");
        }
        String access;
        String secret;
        try {
            var file = properties.credentialsFile();
            if (!Files.isRegularFile(file) || Files.size(file) > 4096) {
                throw new IOException("Invalid credential file");
            }
            var node = JsonMapper.builder().build().readTree(Files.readAllBytes(file));
            if (!node.path("name").asText().equals("docgrid-" + role)) {
                throw new IOException("Credential identity mismatch");
            }
            access = node.path("accessKey").asText();
            secret = node.path("secretKey").asText();
            if (!access.matches("[A-Za-z0-9_-]{16,128}") || !secret.matches("[A-Za-z0-9_-]{16,128}")) {
                throw new IOException("Invalid credential format");
            }
        } catch (Exception e) {
            throw new IOException("Unable to load storage credentials for " + role);
        }
        // Upload and recovery calls occur within existing 30-second database
        // transactions. Three sequential recovery operations must fit that budget.
        boolean worker = role.equals("worker");
        return S3Client.builder()
                .endpointOverride(properties.endpoint())
                .region(Region.of(properties.region()))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(access, secret)))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .httpClientBuilder(Apache5HttpClient.builder()
                        .maxConnections(8)
                        .connectionTimeout(Duration.ofSeconds(3))
                        .connectionAcquisitionTimeout(Duration.ofSeconds(2))
                        .socketTimeout(Duration.ofSeconds(worker ? 30 : 6)))
                .overrideConfiguration(c -> c
                        .retryStrategy(b -> b.maxAttempts(1))
                        .apiCallTimeout(Duration.ofSeconds(worker ? 60 : 8))
                        .apiCallAttemptTimeout(Duration.ofSeconds(worker ? 45 : 7)))
                .build();
    }
}
