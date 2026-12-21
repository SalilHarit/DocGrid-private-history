package com.codeforgelabs.docgrid.storage.s3;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "DOCGRID_S3_TEST", matches = "true")
class S3UploadIntegrationTests {
    @TempDir Path temporary;
    private S3Client client(String role) throws IOException {
        return S3ClientFactory.create(new S3StorageProperties(
                URI.create("http://127.0.0.1:8333"), "us-east-1",
                Path.of(System.getenv("DOCGRID_S3_SECRETS"), "docgrid-" + role + ".json")), role);
    }

    @Test void ownedPromotionAndConditionalRecovery() throws Exception {
        UUID object = UUID.randomUUID(), attempt = UUID.randomUUID();
        String key = object + "/original.pdf";
        byte[] original = {1, 2, 3};
        try (var api = client("api"); var recovery = client("recovery")) {
            var storage = new S3UploadStorage(temporary.toString(), api, recovery);
            storage.prepareNewObject(object);
            try {
                try (var staged = storage.stage(new ByteArrayInputStream(original), 100, object)) {
                    assertEquals(key, storage.promote(staged, object, attempt));
                }
                var head = api.headObject(r -> r.bucket("docgrid-originals").key(key));
                assertEquals(attempt.toString(), head.metadata().get("upload-attempt-id"));
                assertEquals(3L, head.contentLength());
                assertArrayEquals(original, api.getObjectAsBytes(
                        r -> r.bucket("docgrid-originals").key(key)).asByteArray());

                // Provider must actually enforce conditional DELETE, not merely accept the header.
                var denied = assertThrows(S3Exception.class, () -> recovery.deleteObject(
                        r -> r.bucket("docgrid-originals").key(key).ifMatch("\"wrong-etag\"")));
                assertEquals(412, denied.statusCode());
                assertArrayEquals(original, api.getObjectAsBytes(
                        r -> r.bucket("docgrid-originals").key(key)).asByteArray());
                assertThrows(IOException.class, () -> storage.deleteOriginalForRecovery(
                        object, UUID.randomUUID()));
                storage.deleteOriginalForRecovery(object, attempt);
                storage.deleteOriginalForRecovery(object, attempt);
                assertEquals(404, assertThrows(S3Exception.class, () -> api.headObject(
                        r -> r.bucket("docgrid-originals").key(key))).statusCode());
            } finally {
                recovery.deleteObject(r -> r.bucket("docgrid-originals").key(key));
            }
        }
    }

    @Test void collisionAfterPreflightPreservesForeignArtifact() throws Exception {
        UUID object = UUID.randomUUID(), attempt = UUID.randomUUID(), foreign = UUID.randomUUID();
        String key = object + "/original.pdf";
        byte[] winner = {9, 8, 7};
        try (var api = client("api"); var recovery = client("recovery")) {
            var storage = new S3UploadStorage(temporary.toString(), api, recovery);
            storage.prepareNewObject(object);
            api.putObject(r -> r.bucket("docgrid-originals").key(key).ifNoneMatch("*")
                    .metadata(Map.of("upload-attempt-id", foreign.toString())),
                    RequestBody.fromBytes(winner));
            try {
                try (var staged = storage.stage(new ByteArrayInputStream(new byte[]{1, 2, 3}), 100, object)) {
                    assertThrows(IOException.class, () -> storage.promote(staged, object, attempt));
                }
                assertThrows(IOException.class, () -> storage.deleteOriginalForRecovery(object, attempt));
                assertArrayEquals(winner, api.getObjectAsBytes(
                        r -> r.bucket("docgrid-originals").key(key)).asByteArray());
                assertEquals(foreign.toString(), api.headObject(
                        r -> r.bucket("docgrid-originals").key(key)).metadata().get("upload-attempt-id"));
            } finally {
                recovery.deleteObject(r -> r.bucket("docgrid-originals").key(key));
            }
        }
    }
}
