package com.codeforgelabs.docgrid.storage.s3;

import java.net.URI;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "DOCGRID_S3_TEST", matches = "true")
class S3CompatibilityTests {
    private S3Client client(String role) throws Exception {
        return S3ClientFactory.create(new S3StorageProperties(
                URI.create("http://127.0.0.1:8333"), "us-east-1",
                Path.of(System.getenv("DOCGRID_S3_SECRETS"), "docgrid-" + role + ".json")), role);
    }

    @Test
    void crossIdentityRoundTripAndConditionalWrite() throws Exception {
        String key = "sdk-probes/" + UUID.randomUUID();
        byte[] original = "original-content".getBytes(StandardCharsets.UTF_8);
        byte[] result = "result-content".getBytes(StandardCharsets.UTF_8);
        try (var api = client("api"); var worker = client("worker"); var recovery = client("recovery")) {
            try {
                put(api, "docgrid-originals", key, original);
                assertArrayEquals(original, read(worker, "docgrid-originals", key));
                put(worker, "docgrid-results", key, result);
                assertArrayEquals(result, read(api, "docgrid-results", key));
                System.out.println("CROSS_IDENTITY_ROUND_TRIP=PASS");
                var conflict = assertThrows(S3Exception.class,
                        () -> put(api, "docgrid-originals", key, result));
                assertEquals(412, conflict.statusCode());
                assertArrayEquals(original, read(worker, "docgrid-originals", key));
                System.out.println("CONDITIONAL_WRITE=PASS");
            } finally {
                try {
                    recovery.deleteObject(r -> r.bucket("docgrid-originals").key(key));
                } finally {
                    recovery.deleteObject(r -> r.bucket("docgrid-results").key(key));
                }
            }
        }
    }

    private void put(S3Client client, String bucket, String key, byte[] bytes) {
        client.putObject(r -> r.bucket(bucket).key(key).ifNoneMatch("*"), RequestBody.fromBytes(bytes));
    }

    private byte[] read(S3Client client, String bucket, String key) throws Exception {
        try (var stream = client.getObject(r -> r.bucket(bucket).key(key))) {
            return stream.readAllBytes();
        }
    }
}
