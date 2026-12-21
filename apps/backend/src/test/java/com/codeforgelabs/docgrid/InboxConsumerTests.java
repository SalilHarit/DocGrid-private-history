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
    @BeforeEach void reset(){admin.execute("TRUNCATE docgrid_index.completed_job, docgrid_index.inbox_event");}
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
    private long projection(){return admin.queryForObject("SELECT count(*) FROM docgrid_index.completed_job",Long.class);}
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
}
