package com.codeforgelabs.docgrid;

import com.codeforgelabs.docgrid.identity.LocalDocumentOwner;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.containers.GenericContainer;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ActiveProfiles("dev")
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,
    useMainMethod=SpringBootTest.UseMainMethod.ALWAYS,properties={
    "docgrid.test.suite=authorized-search",
    "docgrid.search.enabled=true","docgrid.search.cache.enabled=true",
    "docgrid.search.cache.ttl-seconds=60",
    "DOCGRID_REDIS_PASSWORD=synthetic-redis-cache-password-123456789",
    "docgrid.jobs.enabled=false","docgrid.jobs.remote.enabled=false",
    "docgrid.storage.provider=local",
    "spring.security.user.name=search-owner","spring.security.user.password=synthetic-search-owner",
    "DOCGRID_DEV_PASSWORD=synthetic-search-owner",
    "DOCGRID_DEV_SECOND_USER=search-other","DOCGRID_DEV_SECOND_PASSWORD=synthetic-search-other",
    "DOCGRID_WORKER_USER=search-worker","DOCGRID_WORKER_PASSWORD=synthetic-search-worker-password-123456789",
    "DOCGRID_DB_RUNTIME_PASSWORD=synthetic-search-app",
    "DOCGRID_DB_MIGRATION_PASSWORD=synthetic-test-unused",
    "DOCGRID_DB_SEARCH_PASSWORD=synthetic-search-reader-password-123456789"
})
@Timeout(120)
class DocumentSearchApiTests {
    private static final PostgreSQLContainer pg=PostgreSqlMigrationTests.newPostgres();
    private static JdbcTemplate admin;
    private static final GenericContainer<?> redis=RedisSearchCandidateCacheTests.newRedis();
    @TempDir static Path temp;
    @LocalServerPort int port;
    @Autowired JsonMapper json;
    private static final String OWNER="search-owner",PASS="synthetic-search-owner";
    private static final String OTHER="search-other",OTHER_PASS="synthetic-search-other";
    private static final String READER_PASS="synthetic-search-reader-password-123456789";

    @DynamicPropertySource static void database(DynamicPropertyRegistry registry){
        if(!pg.isRunning()){
            pg.start();
            admin=new JdbcTemplate(new DriverManagerDataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword()));
            admin.execute("CREATE SCHEMA IF NOT EXISTS docgrid");
            admin.execute("GRANT USAGE ON SCHEMA docgrid TO docgrid_app");
            admin.execute("ALTER ROLE docgrid_app LOGIN PASSWORD 'synthetic-search-app'");
            admin.execute("ALTER ROLE docgrid_search_reader LOGIN PASSWORD '"+READER_PASS+"'");
        }
        if(!redis.isRunning())redis.start();
        registry.add("docgrid.redis.host",redis::getHost);
        registry.add("docgrid.redis.port",()->redis.getMappedPort(6379));
        registry.add("spring.datasource.url",pg::getJdbcUrl);
        registry.add("spring.datasource.username",()->"docgrid_app");
        registry.add("spring.datasource.password",()->"synthetic-search-app");
        registry.add("spring.flyway.url",pg::getJdbcUrl);
        registry.add("spring.flyway.user",pg::getUsername);
        registry.add("spring.flyway.password",pg::getPassword);
        registry.add("docgrid.storage.root",()->temp.resolve("storage").toString());
    }
    @AfterAll static void stop(){if(redis.isRunning())redis.stop();if(pg.isRunning())pg.stop();}

    private record Doc(UUID document, UUID version,LocalDocumentOwner owner){}
    private static Doc document(String user,String title){
        var owner=LocalDocumentOwner.fromUsername(user);
        UUID doc=UUID.randomUUID();
        admin.update("INSERT INTO docgrid.document(id,workspace_id,owner_id,title,created_at) VALUES (?,?,?,?,clock_timestamp())",
            doc,owner.workspaceId(),owner.ownerId(),title);
        return new Doc(doc,version(doc,1),owner);
    }
    private static UUID version(UUID document,int n){
        UUID object=UUID.randomUUID(),version=UUID.randomUUID();
        admin.update("INSERT INTO docgrid.stored_object(id,storage_key,sha256,size_bytes,created_at) VALUES (?,?,?,1,clock_timestamp())",
            object,object.toString(),java.nio.ByteBuffer.allocate(32)
                .putLong(object.getMostSignificantBits()).putLong(object.getLeastSignificantBits()).array());
        admin.update("""
            INSERT INTO docgrid.document_version(id,document_id,version_no,object_id,media_type,duplicate_detected_at_upload)
            VALUES (?,?,?,?,'application/pdf',false)
            """,version,document,n,object);
        return version;
    }
    private static UUID project(Doc doc,String body,UUID projectedOwner,boolean wrongDigest){
        return project(doc,body,projectedOwner,wrongDigest,"EXTRACTED");
    }
    private static UUID project(Doc doc,String body,UUID projectedOwner,boolean wrongDigest,String outcome){
        UUID job=UUID.randomUUID(),attempt=UUID.randomUUID(),event=UUID.randomUUID();
        byte[] digest=new byte[32],otherDigest=new byte[32];otherDigest[0]=1;
        String key="job-results/"+job+"/"+attempt+"/result.json";
        admin.update("""
            INSERT INTO docgrid.processing_job(id,document_id,version_id,workspace_id,owner_id,type,processor_version,
                state,attempt_count,result_key,result_sha256,result_size_bytes)
            VALUES (?,?,?,?,?,'EXTRACT_TEXT','native-pdf-v1','SUCCEEDED',1,?,?,100)
            """,job,doc.document(),doc.version(),doc.owner().workspaceId(),doc.owner().ownerId(),key,digest);
        admin.update("""
            INSERT INTO docgrid.job_attempt(id,job_id,attempt_no,worker_id,outcome,ended_at)
            VALUES (?,?,1,'synthetic-search-worker','SUCCEEDED',clock_timestamp()+interval '1 second')
            """,attempt,job);
        admin.update("""
            INSERT INTO docgrid_index.completed_job(job_id,event_id,document_id,version_id,workspace_id,
                processor_version,result_sha256,result_size_bytes,occurred_at)
            VALUES (?,?,?,?,?,'native-pdf-v1',?,100,clock_timestamp())
            """,job,event,doc.document(),doc.version(),doc.owner().workspaceId(),wrongDigest?otherDigest:digest);
        admin.update("UPDATE docgrid_index.index_admission SET state=? WHERE job_id=?","OCR_REQUIRED".equals(outcome)?"NO_TEXT":"INDEXED",job);
        admin.update("""
            INSERT INTO docgrid_index.indexed_result(job_id,owner_id,outcome,content_text)
            VALUES (?,?,?,?)
            """,job,projectedOwner,outcome,body);
        return job;
    }
    private HttpResponse<String> get(String user,String pass,String q,int limit)throws Exception{
        String url="http://127.0.0.1:"+port+"/api/v1/search?q="+URLEncoder.encode(q,StandardCharsets.UTF_8)+"&limit="+limit;
        var builder=HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20)).GET();
        if(user!=null)builder.header("Authorization","Basic "+
            Base64.getEncoder().encodeToString((user+":"+pass).getBytes(StandardCharsets.UTF_8)));
        try(var http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()){
            return http.send(builder.build(),HttpResponse.BodyHandlers.ofString());
        }
    }
    @Test void authenticatedOwnerGetsOnlyOwnMetadataAndNoRawText()throws Exception{
        var a=document(OWNER,"Owner invoice");var b=document(OTHER,"Other invoice");
        project(a,"scopekeyword private secret",a.owner().ownerId(),false);
        project(b,"scopekeyword other secret",b.owner().ownerId(),false);
        var res=get(OWNER,PASS,"scopekeyword",20);
        assertEquals(200,res.statusCode(),res.body());
        assertTrue(res.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        var items=json.readTree(res.body()).get("items");
        assertEquals(1,items.size());
        assertEquals(a.document().toString(),items.get(0).get("documentId").asText());
        assertEquals("Owner invoice",items.get(0).get("title").asText());
        assertFalse(res.body().contains("private secret"));
        assertFalse(res.body().contains(b.document().toString()));
        var other=get(OTHER,OTHER_PASS,"scopekeyword",20);
        assertEquals(200,other.statusCode(),other.body());
        assertEquals(b.document().toString(),json.readTree(other.body()).get("items").get(0).get("documentId").asText());
        assertEquals(401,get(null,null,"scopekeyword",20).statusCode());
        assertEquals(403,get("search-worker","synthetic-search-worker-password-123456789","scopekeyword",20).statusCode());
    }
    @Test void rejectsStaleVersionForgedOwnerAndDigest()throws Exception{
        var old=document(OWNER,"Stale document");
        project(old,"fencekeyword",old.owner().ownerId(),false);
        version(old.document(),2);
        var foreign=document(OTHER,"Foreign document");
        project(foreign,"fencekeyword",LocalDocumentOwner.fromUsername(OWNER).ownerId(),false);
        var wrong=document(OWNER,"Wrong digest");
        project(wrong,"fencekeyword",wrong.owner().ownerId(),true);
        var correct=document(OWNER,"Current document");
        project(correct,"fencekeyword",correct.owner().ownerId(),false);
        var res=get(OWNER,PASS,"fencekeyword",20);
        assertEquals(200,res.statusCode(),res.body());
        var items=json.readTree(res.body()).get("items");
        assertEquals(1,items.size());
        assertEquals(correct.document().toString(),items.get(0).get("documentId").asText());
    }
    @Test void deduplicatesJobsAndRejectsInvalidSearch()throws Exception{
        var a=document(OWNER,"Repeated document");
        project(a,"dedupkeyword",a.owner().ownerId(),false);
        project(a,"dedupkeyword dedupkeyword",a.owner().ownerId(),false);
        var res=get(OWNER,PASS,"dedupkeyword",50);
        assertEquals(200,res.statusCode(),res.body());
        assertEquals(1,json.readTree(res.body()).get("items").size());
        assertEquals(400,get(OWNER,PASS," ",20).statusCode());
        assertEquals(400,get(OWNER,PASS,"x".repeat(257),20).statusCode());
        assertEquals(400,get(OWNER,PASS,"dedupkeyword",51).statusCode());
    }
    @Test void databaseReaderCannotAccessRawTextOrMutateOrReadApiTables(){
        var jdbc=new JdbcTemplate(new DriverManagerDataSource(pg.getJdbcUrl(),"docgrid_search_reader",READER_PASS));
        assertNotNull(jdbc.queryForObject("SELECT count(job_id) FROM docgrid_index.search_chunk",Long.class));
        assertThatThrownBy(()->jdbc.queryForList("SELECT chunk_text FROM docgrid_index.search_chunk"))
            .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(()->jdbc.queryForList("SELECT content_text FROM docgrid_index.indexed_result"))
            .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(()->jdbc.update("DELETE FROM docgrid_index.search_chunk"))
            .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(()->jdbc.queryForList("SELECT id FROM docgrid.processing_job"))
            .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertFalse(admin.queryForObject("SELECT has_any_column_privilege('docgrid_app','docgrid_index.search_chunk','SELECT')",Boolean.class));
    }
    @Test void cachedCandidatesStillRequireAuthoritativeCurrentVersion()throws Exception{
        var doc=document(OWNER,"Cached document");
        project(doc,"cacheauthorizationkeyword",doc.owner().ownerId(),false);
        var first=get(OWNER,PASS,"cacheauthorizationkeyword",20);
        assertEquals(200,first.statusCode(),first.body());
        assertEquals(1,json.readTree(first.body()).get("items").size());
        // If this query misses Redis, the revoked reader permission forces 503.
        admin.execute("REVOKE SELECT (lexemes) ON docgrid_index.search_chunk FROM docgrid_search_reader");
        try{
            var warm=get(OWNER,PASS,"cacheauthorizationkeyword",20);
            assertEquals(200,warm.statusCode(),warm.body());
            assertEquals(1,json.readTree(warm.body()).get("items").size());
            version(doc.document(),2);
            var stale=get(OWNER,PASS,"cacheauthorizationkeyword",20);
            assertEquals(200,stale.statusCode(),stale.body());
            assertEquals(0,json.readTree(stale.body()).get("items").size());
        }finally{
            admin.execute("GRANT SELECT (lexemes) ON docgrid_index.search_chunk TO docgrid_search_reader");
        }
    }
    @Test void committedResultInvalidatesWarmCandidatesBeforeTtl()throws Exception{
        var first=document(OWNER,"First generation document");
        project(first,"generationkeyword",first.owner().ownerId(),false);
        var warm=get(OWNER,PASS,"generationkeyword",20);
        assertEquals(200,warm.statusCode(),warm.body());
        assertEquals(1,json.readTree(warm.body()).get("items").size());
        var next=document(OWNER,"Next generation document");
        project(next,"generationkeyword",next.owner().ownerId(),false);
        var fresh=get(OWNER,PASS,"generationkeyword",20);
        assertEquals(200,fresh.statusCode(),fresh.body());
        assertEquals(2,json.readTree(fresh.body()).get("items").size());
    }
    private HttpResponse<String> compare(String user,String pass,UUID left,UUID right)throws Exception{
        var builder=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/v1/compare?left="+left+"&right="+right))
            .timeout(Duration.ofSeconds(20)).GET();
        if(user!=null)builder.header("Authorization","Basic "+
            Base64.getEncoder().encodeToString((user+":"+pass).getBytes(StandardCharsets.UTF_8)));
        try(var http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()){
            return http.send(builder.build(),HttpResponse.BodyHandlers.ofString());
        }
    }
    @Test void exactBinaryComparisonIndependentOfIndex()throws Exception{
        var a=document(OWNER,"Exact left");var b=document(OWNER,"Exact right");
        admin.update("""
            UPDATE docgrid.stored_object SET sha256=(
                SELECT o.sha256 FROM docgrid.stored_object o JOIN docgrid.document_version v ON v.object_id=o.id WHERE v.id=?
            ) WHERE id=(SELECT object_id FROM docgrid.document_version WHERE id=?)
            """,a.version(),b.version());
        var res=compare(OWNER,PASS,a.document(),b.document());
        assertEquals(200,res.statusCode(),res.body());
        assertEquals("EXACT_BYTES",json.readTree(res.body()).get("status").asText());
        assertTrue(res.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        assertFalse(json.readTree(res.body()).get("suggestedNearDuplicate").asBoolean());
    }
    @Test void labeledLexicalComparisonBaselineAndKnownOrderLimitation()throws Exception{
        var source=document(OWNER,"Baseline");
        project(source,"customer approves payment vendor rejects invoice today",source.owner().ownerId(),false);
        String[] samples={
            "customer approves payment vendor rejects invoice today promptly",
            "customer approves payment vendor rejects invoice",
            "garden flower mountain river ocean cloud",
            "vendor approves payment customer rejects invoice today"
        };
        // Last example deliberately labeled unrelated in meaning despite identical vocabulary:
        // unigram Jaccard cannot distinguish word-order semantics.
        boolean[] labels={true,true,false,false};
        int tp=0,fp=0,fn=0,tn=0;
        for(int i=0;i<samples.length;i++){
            var other=document(OWNER,"Comparison candidate "+i);
            project(other,samples[i],other.owner().ownerId(),false);
            var res=compare(OWNER,PASS,source.document(),other.document());
            assertEquals(200,res.statusCode(),res.body());
            var body=json.readTree(res.body());
            assertEquals("TEXT_COMPARED",body.get("status").asText());
            double expected=switch(i){case 0->7.0/8.0;case 1->6.0/7.0;case 2->0.0;default->1.0;};
            assertEquals(expected,body.get("score").asDouble(),1e-9);
            boolean predicted=body.get("suggestedNearDuplicate").asBoolean();
            if(predicted&&labels[i])tp++;
            else if(predicted)fp++;
            else if(labels[i])fn++;
            else tn++;
        }
        assertEquals(2,tp);assertEquals(1,fp);assertEquals(0,fn);assertEquals(1,tn);
        System.out.printf(Locale.ROOT,"DG015_LEXICAL_FIXTURE_METRICS TP=%d FP=%d FN=%d TN=%d PRECISION=%.4f RECALL=%.4f%n",
            tp,fp,fn,tn,(double)tp/(tp+fp),(double)tp/(tp+fn));
    }
    @Test void comparisonAuthorizationAndInputBoundaries()throws Exception{
        var a=document(OWNER,"Owned comparison");var b=document(OTHER,"Foreign comparison");
        var inaccessible=compare(OWNER,PASS,a.document(),b.document());
        assertEquals(404,inaccessible.statusCode());
        assertEquals(404,compare(OWNER,PASS,a.document(),UUID.randomUUID()).statusCode());
        assertEquals(400,compare(OWNER,PASS,a.document(),a.document()).statusCode());
        assertEquals(401,compare(null,null,a.document(),b.document()).statusCode());
        assertEquals(403,compare("search-worker","synthetic-search-worker-password-123456789",a.document(),b.document()).statusCode());
    }
    @Test void pendingNoTextAndInsufficientTextAreNotSimilar()throws Exception{
        var a=document(OWNER,"Ready");var pending=document(OWNER,"Pending");
        project(a,"one two three four five six",a.owner().ownerId(),false);
        var response=compare(OWNER,PASS,a.document(),pending.document());
        assertEquals(200,response.statusCode(),response.body());
        assertEquals("INDEX_PENDING",json.readTree(response.body()).get("status").asText());
        var noText=document(OWNER,"No text");
        project(noText,"",noText.owner().ownerId(),false,"OCR_REQUIRED");
        response=compare(OWNER,PASS,a.document(),noText.document());
        assertEquals(200,response.statusCode(),response.body());
        assertEquals("NO_TEXT",json.readTree(response.body()).get("status").asText());
        var shortText=document(OWNER,"Short");
        project(shortText,"one two",shortText.owner().ownerId(),false);
        response=compare(OWNER,PASS,a.document(),shortText.document());
        assertEquals(200,response.statusCode(),response.body());
        assertEquals("INSUFFICIENT_TEXT",json.readTree(response.body()).get("status").asText());
        assertFalse(json.readTree(response.body()).get("suggestedNearDuplicate").asBoolean());
    }
    @Test void comparisonRejectsStaleOrMismatchedProjection()throws Exception{
        var a=document(OWNER,"Correct");var b=document(OWNER,"Wrong descriptor");
        project(a,"one two three four five six",a.owner().ownerId(),false);
        project(b,"one two three four five six",b.owner().ownerId(),true);
        var res=compare(OWNER,PASS,a.document(),b.document());
        assertEquals(200,res.statusCode(),res.body());
        assertEquals("INDEX_PENDING",json.readTree(res.body()).get("status").asText());
        var fresh=document(OWNER,"Fresh");
        project(fresh,"one two three four five six",fresh.owner().ownerId(),false);
        version(fresh.document(),2);
        res=compare(OWNER,PASS,a.document(),fresh.document());
        assertEquals(200,res.statusCode(),res.body());
        assertEquals("INDEX_PENDING",json.readTree(res.body()).get("status").asText());
    }
    @Test void readerFailureFailsClosed()throws Exception{
        admin.execute("REVOKE SELECT (lexemes) ON docgrid_index.search_chunk FROM docgrid_search_reader");
        try{
            var res=get(OWNER,PASS,"unavailablekeyword",20);
            assertEquals(503,res.statusCode(),res.body());
            assertFalse(res.body().contains("docgrid_index"));
        }finally{
            admin.execute("GRANT SELECT (lexemes) ON docgrid_index.search_chunk TO docgrid_search_reader");
        }
    }
}
