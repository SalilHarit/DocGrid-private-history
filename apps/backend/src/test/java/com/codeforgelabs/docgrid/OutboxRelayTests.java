package com.codeforgelabs.docgrid;

import com.codeforgelabs.docgrid.event.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;

class OutboxRelayTests {
    static PostgreSQLContainer postgres;
    static KafkaContainer kafka;
    static JdbcTemplate admin;
    static DriverManagerDataSource source;
    static final JsonMapper mapper=JsonMapper.builder().build();
    @BeforeAll static void setup() {
        postgres=PostgreSqlMigrationTests.newPostgres();postgres.start();
        Flyway.configure().dataSource(postgres.getJdbcUrl(),postgres.getUsername(),postgres.getPassword())
            .schemas("docgrid").defaultSchema("docgrid").load().migrate();
        admin=new JdbcTemplate(new DriverManagerDataSource(postgres.getJdbcUrl(),postgres.getUsername(),postgres.getPassword()));
        admin.execute("ALTER ROLE docgrid_relay LOGIN PASSWORD 'synthetic-relay-password'");
        source=new DriverManagerDataSource(postgres.getJdbcUrl(),"docgrid_relay","synthetic-relay-password");
        kafka=new KafkaContainer(DockerImageName.parse("apache/kafka@sha256:5cc2a2fd93fa2687b44015eee04fb2c3edd9e526bd64bf8bec5ff1e268772e0e"))
            .withEnv("KAFKA_HEAP_OPTS","-Xms256m -Xmx512m").withStartupTimeout(Duration.ofSeconds(90));
        kafka.start();
    }
    @AfterAll static void cleanup(){try{if(kafka!=null)kafka.stop();}finally{if(postgres!=null)postgres.stop();}}
    @BeforeEach void reset(){admin.execute("TRUNCATE docgrid.outbox_event");}
    private UUID event(){
        UUID id=UUID.randomUUID(),aggregate=UUID.randomUUID();
        admin.update("""
            INSERT INTO docgrid.outbox_event(event_id,aggregate_id,aggregate_version,type,schema_version,producer,correlation_id,payload)
            VALUES (?,?,1,'JobCompleted',1,'docgrid-job',?, '{}'::jsonb)
            """,id,aggregate,aggregate);
        return id;
    }
    private boolean published(UUID id){
        return Boolean.TRUE.equals(admin.queryForObject("SELECT published_at IS NOT NULL FROM docgrid.outbox_event WHERE event_id=?",Boolean.class,id));
    }
    private String topic() throws Exception{
        String topic="docgrid.relay."+UUID.randomUUID();
        try(var client=Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG,kafka.getBootstrapServers()))){
            client.createTopics(List.of(new NewTopic(topic,1,(short)1))).all().get(15,TimeUnit.SECONDS);
        }
        return topic;
    }
    private List<ConsumerRecord<String,String>> records(String topic,int count){
        try(var consumer=new KafkaConsumer<String,String>(Map.of(
            ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG,kafka.getBootstrapServers(),
            ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG,StringDeserializer.class,
            ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG,StringDeserializer.class,
            ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG,false))){
            var partition=new TopicPartition(topic,0);
            consumer.assign(List.of(partition));consumer.seekToBeginning(List.of(partition));
            var result=new ArrayList<ConsumerRecord<String,String>>();
            long end=System.nanoTime()+Duration.ofSeconds(20).toNanos();
            while(result.size()<count&&System.nanoTime()<end)consumer.poll(Duration.ofMillis(500)).forEach(result::add);
            return result;
        }
    }
    @Test @Timeout(30) void concurrentClaimsAndExpiredOwnerAreFenced() throws Exception{
        UUID id=event();
        var repository=new OutboxRepository(source,3);
        var barrier=new CyclicBarrier(2);
        try(var pool=Executors.newFixedThreadPool(2)){
            Callable<Optional<OutboxRepository.Event>> task=()->{barrier.await(5,TimeUnit.SECONDS);return repository.claim();};
            var a=pool.submit(task);var b=pool.submit(task);
            var claims=java.util.stream.Stream.of(a.get(5,TimeUnit.SECONDS),b.get(5,TimeUnit.SECONDS)).flatMap(Optional::stream).toList();
            assertThat(claims).hasSize(1);
            var old=claims.getFirst();
            OutboxRepository.Event next=null;
            long end=System.nanoTime()+Duration.ofSeconds(10).toNanos();
            while(next==null&&System.nanoTime()<end){next=repository.claim().orElse(null);if(next==null)Thread.sleep(50);}
            assertThat(next).isNotNull();assertThat(next.eventId()).isEqualTo(id);
            assertThat(next.claimToken()).isNotEqualTo(old.claimToken());
            assertThat(repository.markPublished(old)).isFalse();assertThat(repository.retry(old)).isFalse();
            assertThat(repository.markPublished(next)).isTrue();assertThat(published(id)).isTrue();
        }
    }
    private OutboxRelay.Outcome awaitPublication(OutboxRelay relay)throws Exception{
        long end=System.nanoTime()+Duration.ofSeconds(12).toNanos();
        OutboxRelay.Outcome outcome=OutboxRelay.Outcome.EMPTY;
        while(outcome==OutboxRelay.Outcome.EMPTY&&System.nanoTime()<end){
            outcome=relay.publishOne();if(outcome==OutboxRelay.Outcome.EMPTY)Thread.sleep(50);
        }
        return outcome;
    }
    @Test @Timeout(60) void failedPublishRemainsDurableThenPublishesToBroker() throws Exception{
        UUID id=event();var repository=new OutboxRepository(source,60);
        var failed=new OutboxRelay(repository,e->{throw new java.io.IOException("synthetic broker failure");});
        assertThat(failed.publishOne()).isEqualTo(OutboxRelay.Outcome.RETRY);
        assertThat(published(id)).isFalse();
        String topic=topic();
        try(var publisher=new KafkaOutboxPublisher(kafka.getBootstrapServers(),topic)){
            assertThat(awaitPublication(new OutboxRelay(repository,publisher))).isEqualTo(OutboxRelay.Outcome.PUBLISHED);
            assertThat(published(id)).isTrue();
            var rec=records(topic,1);assertThat(rec).hasSize(1);
            assertThat(mapper.readTree(rec.getFirst().value()).get("eventId").asText()).isEqualTo(id.toString());
        }
    }
    @Test @Timeout(60) void acknowledgedButUnmarkedEventReplaysWithSameIdentity() throws Exception{
        UUID id=event();String topic=topic();
        try(var publisher=new KafkaOutboxPublisher(kafka.getBootstrapServers(),topic)){
            var first=new OutboxRepository(source,2).claim().orElseThrow();
            publisher.publish(first);assertThat(published(id)).isFalse();
            var replacement=new OutboxRepository(source,60);
            assertThat(awaitPublication(new OutboxRelay(replacement,publisher))).isEqualTo(OutboxRelay.Outcome.PUBLISHED);
            assertThat(replacement.markPublished(first)).isFalse();assertThat(published(id)).isTrue();
            assertThat(admin.queryForObject("SELECT delivery_attempts FROM docgrid.outbox_event WHERE event_id=?",Long.class,id)).isEqualTo(2L);
            var rec=records(topic,2);assertThat(rec).hasSize(2);
            assertThat(rec.get(0).key()).isEqualTo(rec.get(1).key());
            assertThat(rec.get(0).value()).isEqualTo(rec.get(1).value());
            assertThat(mapper.readTree(rec.get(0).value()).get("eventId").asText()).isEqualTo(id.toString());
        }
    }
    @Test void relayRoleCannotModifyPayloadOrReadJobs(){
        var jdbc=new JdbcTemplate(source);UUID id=event();
        assertThatThrownBy(()->jdbc.update("UPDATE docgrid.outbox_event SET payload='{}'::jsonb WHERE event_id=?",id))
            .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(()->jdbc.queryForObject("SELECT count(*) FROM docgrid.processing_job",Long.class))
            .isInstanceOf(org.springframework.dao.DataAccessException.class);
    }
}
