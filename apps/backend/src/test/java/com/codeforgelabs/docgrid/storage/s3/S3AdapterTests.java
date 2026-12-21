package com.codeforgelabs.docgrid.storage.s3;

import com.codeforgelabs.docgrid.storage.*;
import java.net.URI;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.*;
import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.json.JsonMapper;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="DOCGRID_S3_TEST", matches="true")
class S3AdapterTests {
    private S3Client client(String role) throws Exception {
        return S3ClientFactory.create(new S3StorageProperties(URI.create("http://127.0.0.1:8333"), "us-east-1", Path.of(System.getenv("DOCGRID_S3_SECRETS"), "docgrid-" + role + ".json")), role);
    }
    @Test void readAndPublish() throws Exception {
        UUID id = UUID.randomUUID(), job = UUID.randomUUID(), lease = UUID.randomUUID();
        String key = id + "/original.pdf", result = PublishedResult.keyFor(job, lease);
        byte[] bytes = {1,2,3};
        try (var api = client("api"); var worker = client("worker"); var recovery = client("recovery")) {
            try {
                api.putObject(r -> r.bucket("docgrid-originals").key(key).ifNoneMatch("*"), RequestBody.fromBytes(bytes));
                var reader = new S3OriginalDocumentReader(worker);
                assertThrows(IOException.class, () -> reader.original(id, key, 4));
                try (var stream = reader.original(id, key, 3).openStream()) { assertArrayEquals(bytes, stream.readAllBytes()); }
                var storage = new S3JobResultStorage(worker, JsonMapper.builder().build());
                var content = new ResultContent(id, "SUCCESS", "example");
                var published = storage.publish(job, lease, content);
                assertThrows(IOException.class, () -> storage.publish(job, lease, content));
                var actual = api.getObjectAsBytes(r -> r.bucket("docgrid-results").key(result)).asByteArray();
                assertEquals(published.sizeBytes(), actual.length);
                assertEquals(published.sha256(), HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(actual)));
            } finally {
                try { recovery.deleteObject(r -> r.bucket("docgrid-originals").key(key)); }
                finally { recovery.deleteObject(r -> r.bucket("docgrid-results").key(result)); }
            }
        }
    }
    @Test void concurrentConditionalCreation() throws Exception {
        try (var api = client("api"); var recovery = client("recovery"); var pool = Executors.newFixedThreadPool(2)) {
            for (int i=0; i<20; i++) {
                String key = "sdk-probes/" + UUID.randomUUID();
                var barrier = new CyclicBarrier(2);
                try {
                    Callable<Integer> first = () -> put(api,key,1,barrier);
                    Callable<Integer> second = () -> put(api,key,2,barrier);
                    var a = pool.submit(first); var b = pool.submit(second);
                    int x = a.get(90, TimeUnit.SECONDS), y = b.get(90, TimeUnit.SECONDS);
                    assertTrue((x==200 && y==412)||(y==200 && x==412), "Unexpected outcomes: " + x + "," + y);
                    assertArrayEquals(new byte[]{(byte)(x==200?1:2)}, api.getObjectAsBytes(r -> r.bucket("docgrid-originals").key(key)).asByteArray());
                } finally { recovery.deleteObject(r -> r.bucket("docgrid-originals").key(key)); }
            }
        }
    }
    private int put(S3Client client,String key,int value,CyclicBarrier barrier) throws Exception {
        barrier.await(10,TimeUnit.SECONDS);
        try { return client.putObject(r -> r.bucket("docgrid-originals").key(key).ifNoneMatch("*"),RequestBody.fromBytes(new byte[]{(byte)value})).sdkHttpResponse().statusCode(); }
        catch(S3Exception e) { return e.statusCode(); }
    }
}