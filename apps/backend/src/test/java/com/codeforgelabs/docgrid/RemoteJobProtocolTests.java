package com.codeforgelabs.docgrid;

import com.codeforgelabs.docgrid.document.application.DocumentUploadService;
import com.codeforgelabs.docgrid.job.application.JobCancellationService;
import com.codeforgelabs.docgrid.job.application.JobSubmissionService;
import com.codeforgelabs.docgrid.job.application.RemoteClaim;
import com.codeforgelabs.docgrid.job.infrastructure.HttpJobCoordinationClient;
import com.codeforgelabs.docgrid.processing.DocumentProcessor;
import com.codeforgelabs.docgrid.processing.PdfTextProcessor;
import com.codeforgelabs.docgrid.storage.JobResultStorage;
import com.codeforgelabs.docgrid.storage.PublishedResult;
import com.codeforgelabs.docgrid.storage.ResultContent;
import com.codeforgelabs.docgrid.storage.s3.S3OriginalDocumentReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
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
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "DOCGRID_S3_TEST", matches = "true")
@ActiveProfiles("dev")
@Import(PostgreSqlMigrationTests.ContainerConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS, properties = {
        "docgrid.test.suite=remote-coordination",
        "DOCGRID_DB_RUNTIME_PASSWORD=test",
        "DOCGRID_DB_MIGRATION_PASSWORD=test",
        "DOCGRID_DEV_PASSWORD=protocol-test-user",
        "spring.security.user.name=protocol-owner",
        "spring.security.user.password=protocol-test-user",
        "DOCGRID_WORKER_USER=protocol-worker-a",
        "DOCGRID_WORKER_PASSWORD=synthetic-worker-a-password-1234567890",
        "DOCGRID_WORKER_SECOND_USER=protocol-worker-b",
        "DOCGRID_WORKER_SECOND_PASSWORD=synthetic-worker-b-password-1234567890",
        "docgrid.storage.provider=s3",
        "docgrid.jobs.remote.enabled=true",
        "docgrid.jobs.enabled=false",
        "docgrid.index.results.enabled=true",
        "DOCGRID_INDEXER_USER=protocol-indexer",
        "DOCGRID_INDEXER_PASSWORD=synthetic-indexer-password-1234567890"
})
@Timeout(120)
class RemoteJobProtocolTests {
    private static final String OWNER = "protocol-owner";
    private static final String A = "protocol-worker-a";
    private static final String B = "protocol-worker-b";
    private static final String PA = "synthetic-worker-a-password-1234567890";
    private static final String PB = "synthetic-worker-b-password-1234567890";
    @TempDir static Path temporary;

    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        registry.add("docgrid.storage.root", () -> temporary.resolve("staging").toString());
        registry.add("docgrid.storage.s3.credentials-directory", () -> System.getenv("DOCGRID_S3_SECRETS"));
    }

    @LocalServerPort int port;
    @Autowired DocumentUploadService uploads;
    @Autowired JobSubmissionService jobs;
    @Autowired JobCancellationService cancellations;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;
    @Autowired JobResultStorage results;
    @Autowired @Qualifier("docgridS3Worker") S3Client workerStorage;
    @Autowired @Qualifier("docgridS3Recovery") S3Client recovery;

    @Test void httpClaimRealPdfCompletionAndExactReplay() throws Exception {
        try (var fixture = fixture(); var a = client(A, PA); var b = client(B, PB)) {
            var remote = a.claimRemote().orElseThrow();
            var claim = remote.claim();
            UUID job = claim.jobId(), token = claim.leaseToken();
            assertEquals(fixture.job(), job);
            assertEquals(fixture.key(), remote.storageKey());
            assertEquals(fixture.bytes().length, remote.sizeBytes());
            assertEquals(digest(fixture.bytes()), remote.sha256());
            assertEquals(A, jdbc.queryForObject("SELECT worker_id FROM docgrid.job_attempt WHERE id=?",
                    String.class, token));
            assertTrue(a.claimRemote().isEmpty());
            assertFalse(b.heartbeat(job, token));
            assertFalse(b.fail(job, token, "INVALID_PDF", false));
            assertFalse(b.acknowledgeCancellation(job, token));
            assertTrue(a.heartbeat(job, token));

            String key = PublishedResult.keyFor(job, token);
            fixture.resultKey = key;
            var missing = new PublishedResult(key, 10, "0".repeat(64));
            assertEquals("Coordinator HTTP 422", assertThrows(
                    HttpJobCoordinationClient.CoordinationException.class,
                    () -> a.complete(job, token, missing)).getMessage());
            assertEquals("RUNNING", state(job));

            // Use worker credentials, the claim descriptor and actual PDFBox processing.
            byte[] original;
            try (var input = new S3OriginalDocumentReader(workerStorage)
                    .original(remote.objectId(), remote.storageKey(), remote.sizeBytes()).openStream()) {
                original = input.readNBytes(Math.toIntExact(remote.sizeBytes()) + 1);
            }
            assertArrayEquals(fixture.bytes(), original);
            assertEquals(remote.sha256(), digest(original));
            Path file = Files.createTempFile(temporary, "remote-", ".pdf");
            DocumentProcessor.Result extracted;
            try {
                Files.write(file, original);
                extracted = new PdfTextProcessor().process(file,
                        new DocumentProcessor.Limits(100, 1024 * 1024, Duration.ofSeconds(15)));
            } finally {
                Files.deleteIfExists(file);
            }
            assertTrue(extracted.text().contains("DOCGRID REMOTE PROTOCOL"));
            var published = results.publish(job, token,
                    new ResultContent(claim.documentId(), extracted.outcome().name(), extracted.text()));
            var wrongDigest = new PublishedResult(key, published.sizeBytes(), "0".repeat(64));
            assertFalse(b.complete(job, token, published));
            assertEquals("Coordinator HTTP 422", assertThrows(
                    HttpJobCoordinationClient.CoordinationException.class,
                    () -> a.complete(job, token, wrongDigest)).getMessage());
            assertEquals("RUNNING", state(job));
            try (var threads = Executors.newFixedThreadPool(2)) {
                var first = threads.submit(() -> a.complete(job, token, published));
                var second = threads.submit(() -> a.complete(job, token, published));
                assertTrue(first.get(25, TimeUnit.SECONDS));
                assertTrue(second.get(25, TimeUnit.SECONDS));
            }
            assertTrue(a.complete(job, token, published));
            assertFalse(a.complete(job, token, wrongDigest));
            assertFalse(b.complete(job, token, published));
            assertEquals("SUCCEEDED", state(job));
            assertEquals(published.sha256(), jdbc.queryForObject(
                    "SELECT encode(result_sha256,'hex') FROM docgrid.processing_job WHERE id=?", String.class, job));
            assertEquals(published.sizeBytes(), jdbc.queryForObject(
                    "SELECT result_size_bytes FROM docgrid.processing_job WHERE id=?", Long.class, job).longValue());
            assertEquals(1, jdbc.queryForObject(
                    "SELECT count(*) FROM docgrid.job_attempt WHERE job_id=? AND outcome='SUCCEEDED'", Integer.class, job));
            System.out.println("REMOTE_PDF_COMPLETION_VERIFIED job=" + job);
        }
    }

    @Test void matchingDigestIsInsufficientWhenEnvelopeBelongsToAnotherDocument() throws Exception {
        try (var fixture = fixture(); var a = client(A, PA)) {
            var claim = a.claimRemote().orElseThrow().claim();
            UUID job = claim.jobId(), token = claim.leaseToken();
            assertEquals(fixture.job(), job);
            fixture.resultKey = PublishedResult.keyFor(job, token);
            var mismatched = results.publish(job, token,
                    new ResultContent(UUID.randomUUID(), "EXTRACTED", "wrong document"));
            assertEquals("Coordinator HTTP 422", assertThrows(
                    HttpJobCoordinationClient.CoordinationException.class,
                    () -> a.complete(job, token, mismatched)).getMessage());
            assertEquals("RUNNING", state(job));
            assertTrue(a.fail(job, token, "INVALID_PDF", true));
            assertEquals("FAILED", state(job)); // server derives permanent disposition
        }
    }

    @Test void concurrentWorkersClaimOnlyOnceAndCancellationIsFenced() throws Exception {
        try (var fixture = fixture(); var a = client(A, PA); var b = client(B, PB);
                var threads = Executors.newFixedThreadPool(2)) {
            var first = threads.submit(a::claimRemote);
            var second = threads.submit(b::claimRemote);
            var one = first.get(25, TimeUnit.SECONDS);
            var two = second.get(25, TimeUnit.SECONDS);
            assertNotEquals(one.isPresent(), two.isPresent());
            RemoteClaim remote = one.orElseGet(two::orElseThrow);
            var winner = one.isPresent() ? a : b;
            var loser = one.isPresent() ? b : a;
            UUID job = remote.claim().jobId(), token = remote.claim().leaseToken();
            assertEquals(fixture.job(), job);
            assertEquals(1, jdbc.queryForObject(
                    "SELECT count(*) FROM docgrid.job_attempt WHERE job_id=?", Integer.class, job));
            cancellations.cancel(OWNER, job);
            assertFalse(winner.heartbeat(job, token));
            assertFalse(loser.acknowledgeCancellation(job, token));
            assertTrue(winner.acknowledgeCancellation(job, token));
            assertEquals("CANCELLED", state(job));
        }
    }

    @Test void expiredLeaseCannotCommitEvenWithAValidArtifact() throws Exception {
        try (var fixture = fixture(); var a = client(A, PA)) {
            var claim = a.claimRemote().orElseThrow().claim();
            UUID job = claim.jobId(), token = claim.leaseToken();
            assertEquals(fixture.job(), job);
            fixture.resultKey = PublishedResult.keyFor(job, token);
            var result = results.publish(job, token,
                    new ResultContent(claim.documentId(), "EXTRACTED", "expired"));
            assertEquals(1, jdbc.update("""
                    UPDATE docgrid.processing_job SET lease_until=clock_timestamp()-interval '1 second'
                    WHERE id=? AND lease_token=?
                    """, job, token));
            assertFalse(a.heartbeat(job, token));
            assertFalse(a.complete(job, token, result));
            assertEquals("RUNNING", state(job));
            assertNull(jdbc.queryForObject("SELECT result_key FROM docgrid.processing_job WHERE id=?", String.class, job));
        }
    }

    @Test void httpAuthorizationAndBodyBoundariesAreEnforced() throws Exception {
        try (var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER).build()) {
            String claim = "/internal/v1/jobs/claim";
            assertEquals(401, raw(http, claim, null, null, null));
            assertEquals(401, raw(http, claim, A, "invalid-password", null));
            assertEquals(403, raw(http, claim, OWNER, "protocol-test-user", null));
            String heartbeat = "/internal/v1/jobs/" + UUID.randomUUID() + "/heartbeat";
            assertEquals(400, raw(http, heartbeat, A, PA, "{"));
            assertEquals(413, raw(http, heartbeat, A, PA, "x".repeat(4097)));
            assertEquals(400, raw(http, heartbeat, A, PA, "{}"));
            assertEquals(400, raw(http, heartbeat, A, PA,
                    "{\"token\":null,\"token\":null}"));
            assertEquals(409, raw(http, heartbeat, A, PA, "{\"token\":\"" + UUID.randomUUID() + "\"}"));
            var request = HttpRequest.newBuilder(endpoint().resolve("/api/v1/documents"))
                    .timeout(Duration.ofSeconds(15)).header("Authorization", basic(A, PA)).GET().build();
            assertEquals(403, http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
        }
    }

    @Test void indexerReadsOnlyCommittedVerifiedResultWithDistinctIdentity() throws Exception {
        try (var fixture=fixture(); var a=client(A,PA);
                var http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                    .followRedirects(HttpClient.Redirect.NEVER).build()) {
            var claim=a.claimRemote().orElseThrow().claim();
            UUID job=claim.jobId(),token=claim.leaseToken();
            assertEquals(fixture.job(),job);
            String text="DOCGRID INDEX RESULT";
            fixture.resultKey=PublishedResult.keyFor(job,token);
            var result=results.publish(job,token,new ResultContent(claim.documentId(),"EXTRACTED",text));
            assertEquals(404,indexGet(http,job,UUID.randomUUID(),"protocol-indexer","synthetic-indexer-password-1234567890").statusCode());
            assertTrue(a.complete(job,token,result));
            UUID event=jdbc.queryForObject("SELECT event_id FROM docgrid.outbox_event WHERE aggregate_id=?",UUID.class,job);
            var response=indexGet(http,job,event,"protocol-indexer","synthetic-indexer-password-1234567890");
            assertEquals(200,response.statusCode());
            assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
            var body=json.readTree(response.body());
            assertEquals(job.toString(),body.get("jobId").asText());
            assertEquals(event.toString(),body.get("eventId").asText());
            assertEquals(claim.documentId().toString(),body.get("documentId").asText());
            assertEquals(claim.versionId().toString(),body.get("versionId").asText());
            assertEquals(claim.workspaceId().toString(),body.get("workspaceId").asText());
            assertEquals(claim.ownerId().toString(),body.get("ownerId").asText());
            assertEquals(result.sha256(),body.get("resultSha256").asText());
            assertEquals(result.sizeBytes(),body.get("resultSizeBytes").asLong());
            assertEquals(text,body.get("text").asText());
            assertFalse(body.has("leaseToken"));assertFalse(body.has("resultKey"));
            assertEquals(401,indexGet(http,job,event,null,null).statusCode());
            assertEquals(401,indexGet(http,job,event,"protocol-indexer","wrong").statusCode());
            assertEquals(403,indexGet(http,job,event,OWNER,"protocol-test-user").statusCode());
            assertEquals(403,indexGet(http,job,event,A,PA).statusCode());
            assertEquals(404,indexGet(http,job,UUID.randomUUID(),"protocol-indexer","synthetic-indexer-password-1234567890").statusCode());
            var publicRequest=HttpRequest.newBuilder(endpoint().resolve("/api/v1/documents"))
                .header("Authorization",basic("protocol-indexer","synthetic-indexer-password-1234567890")).GET().build();
            assertEquals(403,http.send(publicRequest,HttpResponse.BodyHandlers.discarding()).statusCode());
            recovery.deleteObject(r->r.bucket("docgrid-results").key(result.key()));
            fixture.resultKey=null;
            var missing=indexGet(http,job,event,"protocol-indexer","synthetic-indexer-password-1234567890");
            assertEquals(422,missing.statusCode());
            assertFalse(missing.body().contains(text));
        }
    }

    private HttpResponse<String> indexGet(HttpClient http,UUID job,UUID event,String user,String password)throws Exception{
        var b=HttpRequest.newBuilder(endpoint().resolve("/internal/v1/index/results/"+job+"/"+event))
            .header("X-DocGrid-Indexer","1").timeout(Duration.ofSeconds(20));
        if(user!=null)b.header("Authorization",basic(user,password));
        return http.send(b.GET().build(),HttpResponse.BodyHandlers.ofString());
    }

    @Test void packagedIndexWorkerReadsRealResultAndCommitsOneProjection() throws Exception {
        try(var fixture=fixture();var a=client(A,PA)){
            var candidate = java.util.Optional.<RemoteClaim>empty();

            long claimDeadline = System.nanoTime()
                + Duration.ofSeconds(10).toNanos();

            do {
                candidate = a.claimRemote();

                if (candidate.isPresent()) break;

                assertEquals("QUEUED", state(fixture.job()),
                    "Fixture job unexpectedly left QUEUED state");

                Thread.sleep(100);

            } while (System.nanoTime() < claimDeadline);

            assertTrue(candidate.isPresent(), () ->
                "Fixture job not claimable: " + jdbc.queryForMap("""
                    SELECT state, processor_version,
                           attempt_count, max_attempts,
                           next_run_at,
                           clock_timestamp() AS database_now
                    FROM docgrid.processing_job
                    WHERE id=?
                    """, fixture.job()));

            var claim = candidate.orElseThrow().claim();
            UUID job=claim.jobId(),token=claim.leaseToken();
            assertEquals(fixture.job(),job);
            fixture.resultKey=PublishedResult.keyFor(job,token);
            var result=results.publish(job,token,new ResultContent(claim.documentId(),"EXTRACTED","PACKAGED INDEX WORK"));
            assertTrue(a.complete(job,token,result));
            // Seed the consumer-owned projection from the real committed event in the test only.
            // Kafka-to-projection delivery is separately covered by DG-014.
            jdbc.update("""
                INSERT INTO docgrid_index.completed_job(job_id,event_id,document_id,version_id,workspace_id,
                    processor_version,result_sha256,result_size_bytes,occurred_at)
                SELECT j.id,e.event_id,j.document_id,j.version_id,j.workspace_id,j.processor_version,
                    j.result_sha256,j.result_size_bytes,e.created_at
                FROM docgrid.processing_job j JOIN docgrid.outbox_event e ON e.aggregate_id=j.id
                WHERE j.id=?
                """,job);
            jdbc.execute("ALTER ROLE docgrid_indexer LOGIN PASSWORD 'synthetic-index-work-password'");
            Path base=Path.of(System.getProperty("docgrid.test.indexerDist")).toAbsolutePath();
            Path javaExe=Path.of(System.getProperty("java.home"),"bin",
                System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win")?"java.exe":"java");
            String cp=base.resolve("classes")+java.io.File.pathSeparator+base.resolve("lib")+java.io.File.separator+"*";
            var builder=new ProcessBuilder(javaExe.toString(),"-Duser.timezone=UTC","-Xms32m","-Xmx192m","-cp",cp,
                "com.codeforgelabs.docgrid.index.IndexWorkMain");
            var env=builder.environment();env.clear();
            for(String key:java.util.List.of("SystemRoot","WINDIR","TEMP","TMP")){
                String value=System.getenv(key);if(value!=null)env.put(key,value);
            }
            // ServiceConnection exposes a real JDBC URL; connection metadata does not expose a password.
            try(var conn=jdbc.getDataSource().getConnection()){env.put("DOCGRID_EVENT_DB_URL",conn.getMetaData().getURL());}
            env.put("DOCGRID_DB_INDEXER_PASSWORD","synthetic-index-work-password");
            env.put("DOCGRID_INDEX_API_URL",endpoint().toString());
            env.put("DOCGRID_INDEXER_USER","protocol-indexer");
            env.put("DOCGRID_INDEXER_PASSWORD","synthetic-indexer-password-1234567890");
            Path log=temporary.resolve("index-work-"+job+".log");
            builder.redirectErrorStream(true).redirectOutput(log.toFile());
            var child=builder.start();
            try{
                long deadline=System.nanoTime()+Duration.ofSeconds(45).toNanos();
                while(System.nanoTime()<deadline){
                    if(!child.isAlive())fail("Index worker exited: "+Files.readString(log));
                    String state=jdbc.queryForObject("SELECT state FROM docgrid_index.index_admission WHERE job_id=?",String.class,job);
                    if("INDEXED".equals(state))break;
                    if("FAILED".equals(state))fail("Index worker failed: "+Files.readString(log));
                    Thread.sleep(100);
                }
                assertEquals("INDEXED",jdbc.queryForObject("SELECT state FROM docgrid_index.index_admission WHERE job_id=?",String.class,job),
                    ()->"Index worker timed out");
                assertEquals("PACKAGED INDEX WORK",jdbc.queryForObject("SELECT content_text FROM docgrid_index.indexed_result WHERE job_id=?",String.class,job));
                assertEquals(claim.ownerId(),jdbc.queryForObject("SELECT owner_id FROM docgrid_index.indexed_result WHERE job_id=?",UUID.class,job));
                assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM docgrid_index.indexed_result WHERE job_id=?",Integer.class,job));
                System.out.println("DG015_PACKAGED_INDEX_WORK_VERIFIED");
            }finally{
                child.destroy();if(!child.waitFor(5,TimeUnit.SECONDS)){child.destroyForcibly();assertTrue(child.waitFor(10,TimeUnit.SECONDS));}
            }
        }
    }

    private int raw(HttpClient http, String path, String user, String password, String body) throws Exception {
        var request = HttpRequest.newBuilder(endpoint().resolve(path))
                .header("X-DocGrid-Worker", "1").timeout(Duration.ofSeconds(15));
        if (user != null) request.header("Authorization", basic(user, password));
        if (body == null) request.POST(HttpRequest.BodyPublishers.noBody());
        else request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        return http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private static String basic(String user, String password) {
        return "Basic " + Base64.getEncoder().encodeToString(
                (user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    private URI endpoint() { return URI.create("http://127.0.0.1:" + port); }
    private HttpJobCoordinationClient client(String user, String password) {
        return new HttpJobCoordinationClient(endpoint(), user, password, json);
    }
    private String state(UUID job) {
        return jdbc.queryForObject("SELECT state FROM docgrid.processing_job WHERE id=?", String.class, job);
    }
    private static String digest(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private Fixture fixture() throws Exception {
        assertEquals("docgrid_test", jdbc.queryForObject("SELECT current_database()", String.class));
        byte[] pdf = pdf();
        var document = uploads.upload(new ByteArrayInputStream(pdf), 1024 * 1024,
                "remote-" + UUID.randomUUID() + ".pdf", OWNER);
        String key = jdbc.queryForObject("""
                SELECT o.storage_key FROM docgrid.document_version v
                JOIN docgrid.stored_object o ON o.id=v.object_id WHERE v.id=?
                """, String.class, document.versionId());
        try {
            UUID job = jobs.submit(OWNER, UUID.randomUUID().toString(), document.versionId(), "EXTRACT_TEXT").id();
            return new Fixture(job, key, pdf);
        } catch (RuntimeException failure) {
            recovery.deleteObject(r -> r.bucket("docgrid-originals").key(key));
            throw failure;
        }
    }

    private final class Fixture implements AutoCloseable {
        private final UUID job;
        private final String key;
        private final byte[] bytes;
        private String resultKey;
        Fixture(UUID job, String key, byte[] bytes) { this.job=job; this.key=key; this.bytes=bytes; }
        UUID job() { return job; }
        String key() { return key; }
        byte[] bytes() { return bytes; }
        @Override public void close() {
            try {
                if (resultKey != null) recovery.deleteObject(r -> r.bucket("docgrid-results").key(resultKey));
            } finally {
                recovery.deleteObject(r -> r.bucket("docgrid-originals").key(key));
            }
        }
    }

    private static byte[] pdf() throws Exception {
        try (var document = new PDDocument(); var bytes = new ByteArrayOutputStream()) {
            document.getDocumentInformation().setTitle(UUID.randomUUID().toString());
            var page = new PDPage();
            document.addPage(page);
            try (var content = new PDPageContentStream(document, page)) {
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                content.newLineAtOffset(72, 720);
                content.showText("DOCGRID REMOTE PROTOCOL");
                content.endText();
            }
            document.save(bytes);
            return bytes.toByteArray();
        }
    }
}
