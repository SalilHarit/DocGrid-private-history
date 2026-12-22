package com.codeforgelabs.docgrid;

import com.codeforgelabs.docgrid.event.KafkaOutboxPublisher;
import com.codeforgelabs.docgrid.event.OutboxRepository;
import com.codeforgelabs.docgrid.index.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;

class InboxConsumerTests {
    static PostgreSQLContainer postgres;
    static KafkaContainer kafka;
    static JdbcTemplate admin;
    static DriverManagerDataSource source;
    static final JsonMapper mapper=JsonMapper.builder().build();
    @BeforeAll static void setup(){
        postgres=PostgreSqlMigrationTests.newPostgres();postgres.start();
        Flyway.configure().dataSource(postgres.getJdbcUrl(),postgres.getUsername(),postgres.getPassword())
            .schemas("docgrid").defaultSchema("docgrid").load().migrate();
        admin=new JdbcTemplate(new DriverManagerDataSource(postgres.getJdbcUrl(),postgres.getUsername(),postgres.getPassword()));
        admin.execute("ALTER ROLE docgrid_indexer LOGIN PASSWORD 'synthetic-indexer-password'");
        source=new DriverManagerDataSource(postgres.getJdbcUrl(),"docgrid_indexer","synthetic-indexer-password");
        kafka=new KafkaContainer(DockerImageName.parse("apache/kafka@sha256:5cc2a2fd93fa2687b44015eee04fb2c3edd9e526bd64bf8bec5ff1e268772e0e"))
            .withEnv("KAFKA_HEAP_OPTS","-Xms256m -Xmx512m").withStartupTimeout(Duration.ofSeconds(90));
        kafka.start();
    }
    @AfterAll static void cleanup(){try{if(kafka!=null)kafka.stop();}finally{if(postgres!=null)postgres.stop();}}
    @BeforeEach void reset(){admin.execute("TRUNCATE docgrid_index.embedding_work,docgrid_index.search_chunk, docgrid_index.indexed_result, docgrid_index.index_admission, docgrid_index.completed_job, docgrid_index.inbox_event");}
    private record Fixture(String key,String body,OutboxRepository.Event event){}
    private Fixture fixture(UUID job,UUID id){
        var payload=mapper.createObjectNode();
        payload.put("jobId",job.toString());payload.put("documentId",UUID.randomUUID().toString());
        payload.put("versionId",UUID.randomUUID().toString());payload.put("workspaceId",UUID.randomUUID().toString());
        payload.put("processorVersion","native-pdf-v1");payload.put("resultSha256","a".repeat(64));payload.put("resultSizeBytes",100);
        OffsetDateTime time=OffsetDateTime.now(ZoneOffset.UTC);
        var envelope=mapper.createObjectNode();
        envelope.put("eventId",id.toString());envelope.put("type","JobCompleted");envelope.put("schemaVersion",1);
        envelope.put("occurredAt",time.toInstant().toString());envelope.put("producer","docgrid-job");
        envelope.put("correlationId",job.toString());envelope.put("aggregateId",job.toString());envelope.put("aggregateVersion",1);
        envelope.set("payload",payload);
        return new Fixture(job.toString(),mapper.writeValueAsString(envelope),
            new OutboxRepository.Event(id,job,1,"JobCompleted",1,"docgrid-job",job,mapper.writeValueAsString(payload),time,UUID.randomUUID()));
    }
    private long inbox(){return admin.queryForObject("SELECT count(*) FROM docgrid_index.inbox_event",Long.class);}
    private long projection(){
        long count=admin.queryForObject("SELECT count(*) FROM docgrid_index.completed_job",Long.class);
        assertThat(admin.queryForObject("SELECT count(*) FROM docgrid_index.index_admission",Long.class)).isEqualTo(count);
        return count;
    }
    @Test @Timeout(20) void parallelDuplicateCreatesOneCommittedEffect() throws Exception{
        var f=fixture(UUID.randomUUID(),UUID.randomUUID());var r=new InboxRepository(source);var barrier=new CyclicBarrier(2);
        try(var pool=Executors.newFixedThreadPool(2)){
            Callable<InboxRepository.Outcome> task=()->{barrier.await(5,TimeUnit.SECONDS);return r.accept(f.key(),f.body());};
            var a=pool.submit(task);var b=pool.submit(task);
            assertThat(List.of(a.get(10,TimeUnit.SECONDS),b.get(10,TimeUnit.SECONDS)))
                .containsExactlyInAnyOrder(InboxRepository.Outcome.APPLIED,InboxRepository.Outcome.DUPLICATE);
        }
        assertThat(inbox()).isEqualTo(1L);assertThat(projection()).isEqualTo(1L);
        assertThat(admin.queryForObject("SELECT result_size_bytes FROM docgrid_index.completed_job WHERE job_id=?",Long.class,f.event().aggregateId())).isEqualTo(100L);
    }
    @Test void failedProjectionRollsBackInboxInsertion(){
        var r=new InboxRepository(source);UUID job=UUID.randomUUID();
        var first=fixture(job,UUID.randomUUID());var conflict=fixture(job,UUID.randomUUID());
        assertThat(r.accept(first.key(),first.body())).isEqualTo(InboxRepository.Outcome.APPLIED);
        assertThatThrownBy(()->r.accept(conflict.key(),conflict.body())).isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
        assertThat(inbox()).isEqualTo(1L);assertThat(projection()).isEqualTo(1L);
        assertThat(admin.queryForObject("SELECT count(*) FROM docgrid_index.inbox_event WHERE event_id=?",Long.class,conflict.event().eventId())).isZero();
    }
    @Test void conflictingIdentityAndInvalidEnvelopeAreNotAcknowledged(){
        var r=new InboxRepository(source);UUID job=UUID.randomUUID(),id=UUID.randomUUID();
        var first=fixture(job,id);var changed=fixture(job,id);
        assertThat(r.accept(first.key(),first.body())).isEqualTo(InboxRepository.Outcome.APPLIED);
        assertThatThrownBy(()->r.accept(changed.key(),changed.body())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->r.accept(UUID.randomUUID().toString(),first.body())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->r.accept(first.key(),"{}")).isInstanceOf(IllegalArgumentException.class);
        assertThat(inbox()).isEqualTo(1L);assertThat(projection()).isEqualTo(1L);
    }
    private ConsumerRecord<String,String> next(KafkaInboxConsumer c){
        long end=System.nanoTime()+Duration.ofSeconds(20).toNanos();
        while(System.nanoTime()<end){var r=c.pollOne(Duration.ofMillis(500));if(r.isPresent())return r.get();}
        throw new AssertionError("Kafka record not received");
    }
    @Test @Timeout(90) void databaseCommitBeforeOffsetAckReplaysWithoutDuplicateEffect() throws Exception{
        String topic="docgrid.inbox."+UUID.randomUUID(),group="index-test-"+UUID.randomUUID();
        String bootstrap=kafka.getBootstrapServers();
        try(var client=Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG,bootstrap))){
            client.createTopics(List.of(new NewTopic(topic,1,(short)1))).all().get(15,TimeUnit.SECONDS);
        }
        var f=fixture(UUID.randomUUID(),UUID.randomUUID());
        try(var p=new KafkaOutboxPublisher(bootstrap,topic)){p.publish(f.event());p.publish(f.event());}
        var repo=new InboxRepository(source);
        long firstOffset;
        try(var c=new KafkaInboxConsumer(bootstrap,topic,group,repo)){
            var record=next(c);firstOffset=record.offset();
            assertThat(repo.accept(record.key(),record.value())).isEqualTo(InboxRepository.Outcome.APPLIED);
            // Deliberate failure window: no Kafka commit before closing consumer.
            assertThat(c.committedOffset(new TopicPartition(topic,0))).isEqualTo(-1);
        }
        try(var c=new KafkaInboxConsumer(bootstrap,topic,group,repo)){
            var replay=next(c);assertThat(replay.offset()).isEqualTo(firstOffset);
            assertThat(c.applyAndAcknowledge(replay)).isEqualTo(InboxRepository.Outcome.DUPLICATE);
            var duplicate=next(c);assertThat(duplicate.offset()).isEqualTo(firstOffset+1);
            assertThat(c.applyAndAcknowledge(duplicate)).isEqualTo(InboxRepository.Outcome.DUPLICATE);
            assertThat(c.committedOffset(new TopicPartition(topic,0))).isEqualTo(firstOffset+2);
        }
        assertThat(inbox()).isEqualTo(1L);assertThat(projection()).isEqualTo(1L);
    }
    @Test void indexerCannotReadJobsOrModifyInboxAndProjection(){
        var jdbc=new JdbcTemplate(source);var f=fixture(UUID.randomUUID(),UUID.randomUUID());
        new InboxRepository(source).accept(f.key(),f.body());
        assertThatThrownBy(()->jdbc.queryForObject("SELECT count(*) FROM docgrid.processing_job",Long.class))
            .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(()->jdbc.update("DELETE FROM docgrid_index.inbox_event"))
            .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(()->jdbc.update("UPDATE docgrid_index.completed_job SET result_size_bytes=1"))
            .isInstanceOf(org.springframework.dao.DataAccessException.class);
    }

    @Test void failedIndexAdmissionRollsBackInboxAndProjection(){
        UUID job=UUID.randomUUID();
        var f=fixture(job,UUID.randomUUID());
        admin.execute("ALTER TABLE docgrid_index.index_admission ADD CONSTRAINT reject_fixture CHECK (job_id <> '"+job+"'::uuid)");
        try{
            assertThatThrownBy(()->new InboxRepository(source).accept(f.key(),f.body()))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class)
                .hasMessageContaining("reject_fixture");
            assertThat(inbox()).isZero();
            assertThat(projection()).isZero();
        }finally{admin.execute("ALTER TABLE docgrid_index.index_admission DROP CONSTRAINT reject_fixture");}
        assertThat(new InboxRepository(source).accept(f.key(),f.body())).isEqualTo(InboxRepository.Outcome.APPLIED);
        assertThat(projection()).isEqualTo(1L);
        var jdbc=new JdbcTemplate(source);
        assertThatThrownBy(()->jdbc.update("DELETE FROM docgrid_index.index_admission"))
            .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(()->jdbc.update("UPDATE docgrid_index.index_admission SET queued_at=clock_timestamp()"))
            .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(admin.queryForObject("SELECT has_table_privilege('docgrid_app','docgrid_index.index_admission','SELECT')",Boolean.class)).isFalse();
        assertThat(admin.queryForObject("SELECT has_table_privilege('docgrid_relay','docgrid_index.index_admission','SELECT')",Boolean.class)).isFalse();
    }

    @Test @Timeout(120) void v12UpgradeBackfillsAlreadyAcknowledgedProjection() {
        try(var pg=PostgreSqlMigrationTests.newPostgres()){
            pg.start();
            Flyway.configure().dataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword())
                .schemas("docgrid").defaultSchema("docgrid")
                .target(org.flywaydb.core.api.MigrationVersion.fromVersion("12")).load().migrate();
            var db=new JdbcTemplate(new DriverManagerDataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword()));
            UUID job=UUID.randomUUID(),event=UUID.randomUUID();
            db.update("INSERT INTO docgrid_index.inbox_event(consumer_name,event_id,envelope_sha256) VALUES ('result-index-v1',?,?)",event,new byte[32]);
            db.update("""
                INSERT INTO docgrid_index.completed_job(job_id,event_id,document_id,version_id,workspace_id,
                    processor_version,result_sha256,result_size_bytes,occurred_at)
                VALUES (?,?,?,?,?,'native-pdf-v1',?,100,clock_timestamp())
                """,job,event,UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),new byte[32]);
            var flyway=Flyway.configure().dataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword())
                .schemas("docgrid").defaultSchema("docgrid").target(org.flywaydb.core.api.MigrationVersion.fromVersion("13")).load();
            assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
            assertThat(db.queryForObject("SELECT count(*) FROM docgrid_index.index_admission WHERE job_id=?",Long.class,job)).isEqualTo(1L);
            assertThat(db.queryForObject("SELECT count(*) FROM docgrid_index.inbox_event WHERE event_id=?",Long.class,event)).isEqualTo(1L);
            assertThat(flyway.migrate().migrationsExecuted).isZero();
            assertThat(db.queryForObject("SELECT count(*) FROM docgrid_index.index_admission",Long.class)).isEqualTo(1L);
        }
    }
}
