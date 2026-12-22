package com.codeforgelabs.docgrid;

import com.codeforgelabs.docgrid.embedding.*;
import com.codeforgelabs.docgrid.index.IndexWorkRepository;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.postgresql.PostgreSQLContainer;
import static org.assertj.core.api.Assertions.*;

class EmbeddingWorkRepositoryTests {
    static PostgreSQLContainer pg;
    static JdbcTemplate admin;
    static DriverManagerDataSource source;
    static EmbeddingWorkRepository repo;
    @BeforeAll static void start(){
        pg=PostgreSqlMigrationTests.newPostgres();pg.start();
        migration(pg).load().migrate();admin=admin(pg);source=indexer(pg,admin);
        repo=new EmbeddingWorkRepository(source);
    }
    @AfterAll static void stop(){if(pg!=null)pg.stop();}
    @BeforeEach void reset(){
        admin.execute("TRUNCATE docgrid_index.embedding_work,docgrid_index.search_chunk,docgrid_index.indexed_result,docgrid_index.index_admission,docgrid_index.completed_job,docgrid_index.inbox_event");
    }
    static org.flywaydb.core.api.configuration.FluentConfiguration migration(PostgreSQLContainer p){
        return Flyway.configure().dataSource(p.getJdbcUrl(),p.getUsername(),p.getPassword())
            .schemas("docgrid").defaultSchema("docgrid");
    }
    static JdbcTemplate admin(PostgreSQLContainer p){
        return new JdbcTemplate(new DriverManagerDataSource(p.getJdbcUrl(),p.getUsername(),p.getPassword()));
    }
    static DriverManagerDataSource indexer(PostgreSQLContainer p,JdbcTemplate db){
        db.execute("ALTER ROLE docgrid_indexer LOGIN PASSWORD 'synthetic-embedding-indexer-password'");
        return new DriverManagerDataSource(p.getJdbcUrl(),"docgrid_indexer","synthetic-embedding-indexer-password");
    }
    static UUID publish(JdbcTemplate db,DriverManagerDataSource ds,String outcome,String text){
        UUID job=UUID.randomUUID();
        db.update("""
            INSERT INTO docgrid_index.completed_job(job_id,event_id,document_id,version_id,workspace_id,
                processor_version,result_sha256,result_size_bytes,occurred_at)
            VALUES (?,?,?,?,?,'native-pdf-v1',?,100,clock_timestamp())
            """,job,UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),new byte[32]);
        var worker=new IndexWorkRepository(ds);
        var c=worker.claim().orElseThrow();
        assertThat(c.jobId()).isEqualTo(job);
        assertThat(worker.complete(c,new IndexWorkRepository.Result(c.jobId(),c.eventId(),c.documentId(),
            c.versionId(),c.workspaceId(),UUID.randomUUID(),c.processorVersion(),c.resultSha256(),
            c.resultSizeBytes(),outcome,text))).isTrue();
        return job;
    }
    static float[] unit(){var v=new float[768];v[0]=1;return v;}
    String state(UUID job){return admin.queryForObject("SELECT state FROM docgrid_index.embedding_work WHERE job_id=?",String.class,job);}
    void expire(UUID job){admin.update("UPDATE docgrid_index.embedding_work SET lease_until=clock_timestamp()-interval '1 second' WHERE job_id=?",job);}
    @Test void unicodeWindowsAreBoundedAndNoTextAdmitsNothing(){
        UUID text=publish(admin,source,"EXTRACTED",new String(Character.toChars(0x1F600)).repeat(700));
        UUID empty=publish(admin,source,"OCR_REQUIRED","");
        assertThat(admin.queryForObject("SELECT count(*) FROM docgrid_index.embedding_work WHERE job_id=?",Integer.class,text)).isEqualTo(3);
        assertThat(admin.queryForObject("SELECT count(*) FROM docgrid_index.embedding_work WHERE job_id=?",Integer.class,empty)).isZero();
        for(int i=0;i<3;i++){
            var c=repo.claim().orElseThrow();
            assertThat(c.jobId()).isEqualTo(text);
            assertThat(c.chunkNo()).isEqualTo(i);
            assertThat(c.modelSha256()).isEqualTo(EmbeddingWorkRepository.MODEL_SHA256);
            assertThat(c.text().getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(1280);
            assertThat(repo.complete(c,unit())).isTrue();
        }
        assertThat(repo.claim()).isEmpty();
    }
    @Test @Timeout(30) void concurrentClaimsAndStaleLeaseCannotPublish()throws Exception{
        UUID job=publish(admin,source,"EXTRACTED","synthetic invoice");
        var barrier=new CyclicBarrier(2);
        try(var pool=Executors.newFixedThreadPool(2)){
            Callable<Optional<EmbeddingWorkRepository.Claim>> task=()->{barrier.await(5,TimeUnit.SECONDS);return repo.claim();};
            var a=pool.submit(task);var b=pool.submit(task);
            var claims=List.of(a.get(10,TimeUnit.SECONDS),b.get(10,TimeUnit.SECONDS));
            assertThat(claims.stream().filter(Optional::isPresent).count()).isEqualTo(1);
            var first=claims.stream().flatMap(Optional::stream).findFirst().orElseThrow();
            expire(job);var second=repo.claim().orElseThrow();
            assertThat(second.token()).isNotEqualTo(first.token());
            assertThat(second.attempt()).isEqualTo(2);
            assertThat(repo.complete(first,unit())).isFalse();
            assertThat(repo.fail(first,EmbeddingWorkRepository.Error.UNAVAILABLE,true)).isFalse();
            assertThat(repo.complete(second,unit())).isTrue();
            assertThat(repo.complete(second,unit())).isFalse();
            assertThat(state(job)).isEqualTo("EMBEDDED");
        }
    }
    @Test void boundedRetriesAndCrashedFinalLeaseAreTerminal(){
        UUID job=publish(admin,source,"EXTRACTED","invoice");
        for(int i=1;i<=3;i++){
            var c=repo.claim().orElseThrow();assertThat(c.attempt()).isEqualTo(i);
            assertThat(repo.fail(c,EmbeddingWorkRepository.Error.UNAVAILABLE,true)).isTrue();
            if(i<3)admin.update("UPDATE docgrid_index.embedding_work SET next_attempt_at=clock_timestamp()-interval '1 second' WHERE job_id=?",job);
        }
        assertThat(state(job)).isEqualTo("FAILED");assertThat(repo.claim()).isEmpty();
        UUID crashed=publish(admin,source,"EXTRACTED","receipt");
        for(int i=1;i<=3;i++){assertThat(repo.claim().orElseThrow().attempt()).isEqualTo(i);expire(crashed);}
        assertThat(repo.claim()).isEmpty();assertThat(state(crashed)).isEqualTo("FAILED");
    }
    @Test void executorRunsOutsideTransactionAndPersistsValidVectorOnly(){
        UUID job=publish(admin,source,"EXTRACTED","invoice");
        var e=new EmbeddingWorkExecutor(repo,text->{
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(text).isEqualTo("invoice");return unit();
        });
        assertThat(e.runOne()).isEqualTo(EmbeddingWorkExecutor.Outcome.EMBEDDED);
        assertThat(state(job)).isEqualTo("EMBEDDED");
        assertThat(admin.queryForObject("SELECT docgrid_vector.vector_dims(embedding) FROM docgrid_index.embedding_work WHERE job_id=?",Integer.class,job)).isEqualTo(768);
        UUID invalid=publish(admin,source,"EXTRACTED","invalid model output");
        var bad=new EmbeddingWorkExecutor(repo,text->new float[768]);
        assertThat(bad.runOne()).isEqualTo(EmbeddingWorkExecutor.Outcome.RETRY_OR_FAILED);
        assertThat(state(invalid)).isEqualTo("FAILED");
        assertThatThrownBy(()->EmbeddingWorkRepository.vectorLiteral(new float[767])).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void admissionIsAtomicAndRuntimeCannotInsertOrDeleteWork(){
        UUID job=UUID.randomUUID();
        admin.update("""
            INSERT INTO docgrid_index.completed_job(job_id,event_id,document_id,version_id,workspace_id,
                processor_version,result_sha256,result_size_bytes,occurred_at)
            VALUES (?,?,?,?,?,'native-pdf-v1',?,100,clock_timestamp())
            """,job,UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),new byte[32]);
        var worker=new IndexWorkRepository(source);var c=worker.claim().orElseThrow();
        var r=new IndexWorkRepository.Result(c.jobId(),c.eventId(),c.documentId(),c.versionId(),c.workspaceId(),
            UUID.randomUUID(),c.processorVersion(),c.resultSha256(),c.resultSizeBytes(),"EXTRACTED","invoice");
        admin.execute("ALTER TABLE docgrid_index.embedding_work ADD CONSTRAINT reject_fixture CHECK (job_id <> '"+job+"'::uuid)");
        try{
            assertThatThrownBy(()->worker.complete(c,r)).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            assertThat(admin.queryForObject("SELECT count(*) FROM docgrid_index.indexed_result",Integer.class)).isZero();
            assertThat(admin.queryForObject("SELECT state FROM docgrid_index.index_admission WHERE job_id=?",String.class,job)).isEqualTo("RUNNING");
        }finally{admin.execute("ALTER TABLE docgrid_index.embedding_work DROP CONSTRAINT reject_fixture");}
        assertThat(worker.complete(c,r)).isTrue();
        var runtime=new JdbcTemplate(source);
        assertThatThrownBy(()->runtime.update("DELETE FROM docgrid_index.embedding_work")).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(()->runtime.update("UPDATE docgrid_index.embedding_work SET chunk_no=1")).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(admin.queryForObject("""
            SELECT NOT has_table_privilege('docgrid_app','docgrid_index.embedding_work','SELECT')
               AND NOT has_table_privilege('docgrid_search_reader','docgrid_index.embedding_work','SELECT')
               AND NOT has_table_privilege('docgrid_indexer','docgrid_index.embedding_work','INSERT')
            """,Boolean.class)).isTrue();
    }
    @Test @Timeout(120) void upgradesV17AndBackfillsOnlyExtractedResults(){
        try(var old=PostgreSqlMigrationTests.newPostgres()){
            old.start();migration(old).target(MigrationVersion.fromVersion("17")).load().migrate();
            var db=admin(old);var ds=indexer(old,db);
            UUID job=publish(db,ds,"EXTRACTED","historic invoice");
            publish(db,ds,"OCR_REQUIRED","");
            var flyway=migration(old).load();
            assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
            assertThat(flyway.migrate().migrationsExecuted).isZero();
            assertThat(db.queryForObject("SELECT count(*) FROM docgrid_index.embedding_work",Integer.class)).isEqualTo(1);
            assertThat(new EmbeddingWorkRepository(ds).claim().orElseThrow().jobId()).isEqualTo(job);
        }
    }
}
