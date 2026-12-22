package com.codeforgelabs.docgrid;

import com.codeforgelabs.docgrid.index.IndexWorkRepository;
import com.codeforgelabs.docgrid.index.IndexWorkRepository.*;
import java.util.*;
import java.util.concurrent.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import static org.assertj.core.api.Assertions.*;

class IndexWorkRepositoryTests {
    static PostgreSQLContainer pg;
    static JdbcTemplate admin;
    static DriverManagerDataSource source;
    @BeforeAll static void start(){
        pg=PostgreSqlMigrationTests.newPostgres();pg.start();
        Flyway.configure().dataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword())
            .schemas("docgrid").defaultSchema("docgrid").load().migrate();
        admin=new JdbcTemplate(new DriverManagerDataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword()));
        admin.execute("ALTER ROLE docgrid_indexer LOGIN PASSWORD 'synthetic-index-work-password'");
        source=new DriverManagerDataSource(pg.getJdbcUrl(),"docgrid_indexer","synthetic-index-work-password");
    }
    @AfterAll static void stop(){if(pg!=null)pg.stop();}
    @BeforeEach void reset(){admin.execute("TRUNCATE docgrid_index.embedding_work,docgrid_index.search_chunk,docgrid_index.indexed_result,docgrid_index.index_admission,docgrid_index.completed_job,docgrid_index.inbox_event");}
    private UUID seed(){
        UUID job=UUID.randomUUID();
        admin.update("""
            INSERT INTO docgrid_index.completed_job(job_id,event_id,document_id,version_id,workspace_id,
                processor_version,result_sha256,result_size_bytes,occurred_at)
            VALUES (?,?,?,?,?,'native-pdf-v1',?,100,clock_timestamp())
            """,job,UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),new byte[32]);
        return job;
    }
    private Result result(Claim c){return new Result(c.jobId(),c.eventId(),c.documentId(),c.versionId(),c.workspaceId(),
        UUID.randomUUID(),c.processorVersion(),c.resultSha256(),c.resultSizeBytes(),"EXTRACTED","synthetic text");}
    private String state(UUID job){return admin.queryForObject("SELECT state FROM docgrid_index.index_admission WHERE job_id=?",String.class,job);}
    private long rows(){return admin.queryForObject("SELECT count(*) FROM docgrid_index.indexed_result",Long.class);}
    private void expire(UUID job){admin.update("UPDATE docgrid_index.index_admission SET lease_until=clock_timestamp()-interval '1 second' WHERE job_id=?",job);}

    @Test @Timeout(30) void concurrentClaimAndExpiredLeaseFencesStalePublication()throws Exception{
        UUID job=seed();var repo=new IndexWorkRepository(source);
        var barrier=new CyclicBarrier(2);
        try(var pool=Executors.newFixedThreadPool(2)){
            Callable<Optional<Claim>> work=()->{barrier.await(5,TimeUnit.SECONDS);return repo.claim();};
            var a=pool.submit(work);var b=pool.submit(work);
            var claims=List.of(a.get(10,TimeUnit.SECONDS),b.get(10,TimeUnit.SECONDS));
            assertThat(claims.stream().filter(Optional::isPresent).count()).isEqualTo(1);
            var first=claims.stream().flatMap(Optional::stream).findFirst().orElseThrow();
            expire(job);var second=repo.claim().orElseThrow();
            assertThat(second.attempt()).isEqualTo(2);
            assertThat(second.token()).isNotEqualTo(first.token());
            assertThat(repo.complete(first,result(first))).isFalse();
            assertThat(repo.fail(first,IndexWorkRepository.Error.UNAVAILABLE,true)).isFalse();
            assertThat(repo.complete(second,result(second))).isTrue();
            assertThat(repo.complete(second,result(second))).isFalse();
            assertThat(state(job)).isEqualTo("INDEXED");assertThat(rows()).isEqualTo(1);
        }
    }
    @Test void retryExhaustionAndExpiredFinalLeaseAreTerminal(){
        UUID job=seed();var repo=new IndexWorkRepository(source);
        for(int attempt=1;attempt<=3;attempt++){
            var c=repo.claim().orElseThrow();assertThat(c.attempt()).isEqualTo(attempt);
            assertThat(repo.fail(c,IndexWorkRepository.Error.UNAVAILABLE,true)).isTrue();
            if(attempt<3){
                assertThat(state(job)).isEqualTo("QUEUED");
                admin.update("UPDATE docgrid_index.index_admission SET next_attempt_at=clock_timestamp()-interval '1 second' WHERE job_id=?",job);
            }
        }
        assertThat(state(job)).isEqualTo("FAILED");assertThat(repo.claim()).isEmpty();
        UUID other=seed();
        for(int n=1;n<=3;n++){assertThat(repo.claim().orElseThrow().attempt()).isEqualTo(n);expire(other);}
        assertThat(repo.claim()).isEmpty();assertThat(state(other)).isEqualTo("FAILED");assertThat(rows()).isZero();
    }
    @Test void failedProjectionRollsBackTerminalState(){
        UUID job=seed();var repo=new IndexWorkRepository(source);var c=repo.claim().orElseThrow();
        admin.execute("ALTER TABLE docgrid_index.indexed_result ADD CONSTRAINT reject_text CHECK (content_text<>'synthetic text')");
        try{
            assertThatThrownBy(()->repo.complete(c,result(c))).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            assertThat(state(job)).isEqualTo("RUNNING");assertThat(rows()).isZero();
        }finally{admin.execute("ALTER TABLE docgrid_index.indexed_result DROP CONSTRAINT reject_text");}
        assertThat(repo.complete(c,result(c))).isTrue();assertThat(rows()).isEqualTo(1);
    }
    @Test void mismatchedResultRejectedAndNoTextIsExplicit(){
        UUID job=seed();var repo=new IndexWorkRepository(source);var c=repo.claim().orElseThrow();
        var invalid=new Result(c.jobId(),UUID.randomUUID(),c.documentId(),c.versionId(),c.workspaceId(),UUID.randomUUID(),
            c.processorVersion(),c.resultSha256(),c.resultSizeBytes(),"EXTRACTED","text");
        assertThatThrownBy(()->repo.complete(c,invalid)).isInstanceOf(IllegalArgumentException.class);
        assertThat(state(job)).isEqualTo("RUNNING");
        var noText=new Result(c.jobId(),c.eventId(),c.documentId(),c.versionId(),c.workspaceId(),UUID.randomUUID(),
            c.processorVersion(),c.resultSha256(),c.resultSizeBytes(),"OCR_REQUIRED","");
        assertThat(repo.complete(c,noText)).isTrue();assertThat(state(job)).isEqualTo("NO_TEXT");assertThat(rows()).isEqualTo(1);
        var restricted=new JdbcTemplate(source);
        assertThatThrownBy(()->restricted.update("UPDATE docgrid_index.indexed_result SET content_text='changed'"))
            .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(()->restricted.queryForObject("SELECT count(*) FROM docgrid.processing_job",Long.class))
            .isInstanceOf(org.springframework.dao.DataAccessException.class);
    }
}
