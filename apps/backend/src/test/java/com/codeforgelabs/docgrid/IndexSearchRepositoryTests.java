package com.codeforgelabs.docgrid;

import com.codeforgelabs.docgrid.index.IndexSearchRepository;
import com.codeforgelabs.docgrid.index.IndexWorkRepository;
import com.codeforgelabs.docgrid.index.IndexWorkRepository.*;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class IndexSearchRepositoryTests {
    static PostgreSQLContainer pg;
    static JdbcTemplate admin;
    static DriverManagerDataSource source;
    @BeforeAll static void start(){
        pg=PostgreSqlMigrationTests.newPostgres();pg.start();
        migration(pg).load().migrate();
        admin=admin(pg);
        source=indexer(pg,admin);
    }
    @AfterAll static void stop(){if(pg!=null)pg.stop();}
    @BeforeEach void reset(){
        admin.execute("TRUNCATE docgrid_index.embedding_work,docgrid_index.search_chunk,docgrid_index.indexed_result,docgrid_index.index_admission,docgrid_index.completed_job,docgrid_index.inbox_event");
    }
    private static org.flywaydb.core.api.configuration.FluentConfiguration migration(PostgreSQLContainer p){
        return Flyway.configure().dataSource(p.getJdbcUrl(),p.getUsername(),p.getPassword())
            .schemas("docgrid").defaultSchema("docgrid");
    }
    private static JdbcTemplate admin(PostgreSQLContainer p){
        return new JdbcTemplate(new DriverManagerDataSource(p.getJdbcUrl(),p.getUsername(),p.getPassword()));
    }
    private static DriverManagerDataSource indexer(PostgreSQLContainer p,JdbcTemplate db){
        db.execute("ALTER ROLE docgrid_indexer LOGIN PASSWORD 'synthetic-search-test-password'");
        return new DriverManagerDataSource(p.getJdbcUrl(),"docgrid_indexer","synthetic-search-test-password");
    }
    private static UUID seed(JdbcTemplate db,UUID workspace){
        UUID job=UUID.randomUUID();
        db.update("""
            INSERT INTO docgrid_index.completed_job(job_id,event_id,document_id,version_id,workspace_id,
                processor_version,result_sha256,result_size_bytes,occurred_at)
            VALUES (?,?,?,?,?,'native-pdf-v1',?,100,clock_timestamp())
            """,job,UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),workspace,new byte[32]);
        return job;
    }
    private static Result result(Claim c,UUID owner,String outcome,String body){
        return new Result(c.jobId(),c.eventId(),c.documentId(),c.versionId(),c.workspaceId(),owner,
            c.processorVersion(),c.resultSha256(),c.resultSizeBytes(),outcome,body);
    }
    private static UUID publish(JdbcTemplate db,DriverManagerDataSource ds,UUID workspace,UUID owner,String outcome,String body){
        UUID job=seed(db,workspace);
        var worker=new IndexWorkRepository(ds);
        var claim=worker.claim().orElseThrow();
        assertThat(claim.jobId()).isEqualTo(job);
        assertThat(worker.complete(claim,result(claim,owner,outcome,body))).isTrue();
        return job;
    }
    @Test void findsScopedRankedCandidatesAndOneHitPerJob(){
        UUID workspace=UUID.randomUUID(),owner=UUID.randomUUID();
        UUID high=publish(admin,source,workspace,owner,"EXTRACTED","invoice invoice invoice payment");
        UUID low=publish(admin,source,workspace,owner,"EXTRACTED","invoice payment");
        publish(admin,source,workspace,UUID.randomUUID(),"EXTRACTED","invoice payment");
        publish(admin,source,UUID.randomUUID(),owner,"EXTRACTED","invoice payment");
        UUID repeated=publish(admin,source,workspace,owner,"EXTRACTED",("invoice payment ").repeat(900));
        publish(admin,source,workspace,owner,"OCR_REQUIRED","");
        var search=new IndexSearchRepository(source);
        var hits=search.find(workspace,owner,"INVOICE payment",50);
        assertThat(hits).hasSize(3);
        assertThat(hits.stream().map(IndexSearchRepository.Hit::jobId)).containsExactlyInAnyOrder(high,low,repeated);
        assertThat(hits.stream().map(IndexSearchRepository.Hit::score).toList()).isSortedAccordingTo(Comparator.reverseOrder());
        assertThat(search.find(workspace,owner,"invoice payment",1)).hasSize(1);
        assertThat(search.find(workspace,owner,"invoice missing",50)).isEmpty();
        assertThat(search.find(workspace,owner,"!!!",50)).isEmpty();
        assertThat(search.find(workspace,owner,"invoice' OR 1=1 --",50)).isEmpty();
        assertThatThrownBy(()->search.find(workspace,owner,"x".repeat(257),10)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->search.find(workspace,owner,"invoice",51)).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void boundsMaximumAsciiTextAndFindsBoundaryToken(){
        UUID workspace=UUID.randomUUID(),owner=UUID.randomUUID();
        String body=" ".repeat(8187)+"boundarytoken end ";
        body+= "alpha ".repeat((1048576-body.length())/6);
        UUID job=publish(admin,source,workspace,owner,"EXTRACTED",body);
        assertThat(admin.queryForObject("SELECT count(*) FROM docgrid_index.search_chunk WHERE job_id=?",Integer.class,job))
            .isBetween(2,133);
        assertThat(admin.queryForObject("SELECT max(char_length(chunk_text)) FROM docgrid_index.search_chunk WHERE job_id=?",Integer.class,job))
            .isLessThanOrEqualTo(8192);
        var search=new IndexSearchRepository(source);
        assertThat(search.find(workspace,owner,"boundarytoken end",10)).hasSize(1);
        assertThat(search.find(workspace,owner,"bound",10)).isEmpty();
        assertThat(admin.queryForObject("""
            SELECT count(*) FROM pg_indexes WHERE schemaname='docgrid_index'
              AND indexname='search_chunk_lexemes_idx' AND indexdef LIKE '%USING gin%'
            """,Integer.class)).isEqualTo(1);
    }
    @Test void failedChunkPublicationRollsBackFencedCompletion(){
        UUID job=seed(admin,UUID.randomUUID()),owner=UUID.randomUUID();
        var worker=new IndexWorkRepository(source);var claim=worker.claim().orElseThrow();
        admin.execute("ALTER TABLE docgrid_index.search_chunk ADD CONSTRAINT reject_chunk CHECK (chunk_text<>'blocked')");
        try{
            assertThatThrownBy(()->worker.complete(claim,result(claim,owner,"EXTRACTED","blocked")))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            assertThat(admin.queryForObject("SELECT state FROM docgrid_index.index_admission WHERE job_id=?",String.class,job)).isEqualTo("RUNNING");
            assertThat(admin.queryForObject("SELECT count(*) FROM docgrid_index.indexed_result",Integer.class)).isZero();
            assertThat(admin.queryForObject("SELECT count(*) FROM docgrid_index.search_chunk",Integer.class)).isZero();
        }finally{admin.execute("ALTER TABLE docgrid_index.search_chunk DROP CONSTRAINT reject_chunk");}
        assertThat(worker.complete(claim,result(claim,owner,"EXTRACTED","blocked"))).isTrue();
        assertThat(admin.queryForObject("SELECT count(*) FROM docgrid_index.search_chunk",Integer.class)).isEqualTo(1);
    }
    @Test void projectionPermissionsAndNoText(){
        UUID job=publish(admin,source,UUID.randomUUID(),UUID.randomUUID(),"OCR_REQUIRED","");
        assertThat(admin.queryForObject("SELECT count(*) FROM docgrid_index.search_chunk WHERE job_id=?",Integer.class,job)).isZero();
        assertThat(admin.queryForObject("""
            SELECT has_table_privilege('docgrid_indexer','docgrid_index.search_chunk','SELECT')
                AND NOT has_table_privilege('docgrid_indexer','docgrid_index.search_chunk','INSERT')
                AND NOT has_table_privilege('docgrid_indexer','docgrid_index.search_chunk','UPDATE')
                AND NOT has_table_privilege('docgrid_indexer','docgrid_index.search_chunk','DELETE')
                AND NOT has_table_privilege('docgrid_app','docgrid_index.search_chunk','SELECT')
                AND NOT has_table_privilege('docgrid_relay','docgrid_index.search_chunk','SELECT')
                AND NOT has_function_privilege('docgrid_indexer','docgrid_index.publish_search_chunks()','EXECUTE')
            """,Boolean.class)).isTrue();
        assertThatThrownBy(()->new JdbcTemplate(source).update("INSERT INTO docgrid_index.search_chunk(job_id,chunk_no,chunk_text) VALUES (?,0,'fake')",job))
            .isInstanceOf(org.springframework.dao.DataAccessException.class);
    }
    @Test void generationIsScopedAndRollsBackWithFailedChunks(){
        UUID w=UUID.randomUUID(),o=UUID.randomUUID(),other=UUID.randomUUID();
        var reader=new IndexSearchRepository(source);
        UUID missing=reader.generation(w,o);
        assertEquals(new UUID(0,0),missing);
        publish(admin,source,w,o,"EXTRACTED","first");
        UUID first=reader.generation(w,o);
        assertNotEquals(missing,first);
        publish(admin,source,w,other,"EXTRACTED","other");
        assertEquals(first,reader.generation(w,o));
        assertNotEquals(missing,reader.generation(w,other));
        UUID job=seed(admin,w);
        var worker=new IndexWorkRepository(source);
        var claim=worker.claim().orElseThrow();
        assertEquals(job,claim.jobId());
        admin.execute("ALTER TABLE docgrid_index.search_chunk ADD CONSTRAINT reject_generation CHECK (chunk_text<>'rejected')");
        try{
            assertThatThrownBy(()->worker.complete(claim,result(claim,o,"EXTRACTED","rejected")))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            assertEquals(first,reader.generation(w,o));
        }finally{admin.execute("ALTER TABLE docgrid_index.search_chunk DROP CONSTRAINT reject_generation");}
        assertThat(worker.complete(claim,result(claim,o,"EXTRACTED","rejected"))).isTrue();
        assertNotEquals(first,reader.generation(w,o));
        assertThat(admin.queryForObject("""
            SELECT NOT has_table_privilege('docgrid_indexer','docgrid_index.search_generation','UPDATE')
                AND NOT has_table_privilege('docgrid_search_reader','docgrid_index.search_generation','INSERT')
                AND NOT has_table_privilege('docgrid_app','docgrid_index.search_generation','SELECT')
            """,Boolean.class)).isTrue();
    }
    @Test @Timeout(120) void upgradesV16AndBackfillsScopeGenerations(){
        try(var old=PostgreSqlMigrationTests.newPostgres()){
            old.start();
            migration(old).target(MigrationVersion.fromVersion("16")).load().migrate();
            var db=admin(old);var ds=indexer(old,db);
            UUID w=UUID.randomUUID(),o=UUID.randomUUID();
            publish(db,ds,w,o,"EXTRACTED","first");
            publish(db,ds,w,o,"EXTRACTED","second");
            var flyway=migration(old).target(MigrationVersion.fromVersion("17")).load();
            assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
            assertThat(flyway.migrate().migrationsExecuted).isZero();
            assertThat(db.queryForObject("SELECT count(*) FROM docgrid_index.search_generation",Integer.class)).isEqualTo(1);
            assertNotEquals(new UUID(0,0),new IndexSearchRepository(ds).generation(w,o));
        }
    }
    @Test @Timeout(120) void upgradesV14AndBackfillsExistingResults(){
        try(var old=PostgreSqlMigrationTests.newPostgres()){
            old.start();
            migration(old).target(MigrationVersion.fromVersion("14")).load().migrate();
            var db=admin(old);var ds=indexer(old,db);
            UUID workspace=UUID.randomUUID(),owner=UUID.randomUUID();
            UUID job=publish(db,ds,workspace,owner,"EXTRACTED","historical invoice");
            publish(db,ds,workspace,owner,"OCR_REQUIRED","");
            var flyway=migration(old).target(MigrationVersion.fromVersion("15")).load();
            assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
            assertThat(flyway.migrate().migrationsExecuted).isZero();
            assertThat(db.queryForObject("SELECT count(*) FROM docgrid_index.search_chunk",Integer.class)).isEqualTo(1);
            assertThat(new IndexSearchRepository(ds).find(workspace,owner,"historical",10))
                .extracting(IndexSearchRepository.Hit::jobId).containsExactly(job);
        }
    }
}
