package com.codeforgelabs.docgrid;

import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;
import com.codeforgelabs.docgrid.job.infrastructure.JobLifecycleRepository;
import com.codeforgelabs.docgrid.storage.PublishedResult;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.*;

class EventFailureRecoveryTests {
    @TempDir Path temp;
    private static final JsonMapper mapper=JsonMapper.builder().build();

    @Test @Timeout(300) void brokerUnavailableDuringJobCommitThenRecovers() throws Exception {
        scenario(false);
    }
    @Test @Timeout(300) void relayKilledAfterBrokerAckReplaysWithoutDuplicateEffect() throws Exception {
        scenario(true);
    }

    private void scenario(boolean crash) throws Exception {
        try(var postgres=PostgreSqlMigrationTests.newPostgres();
            var kafka=new KafkaContainer(DockerImageName.parse("apache/kafka@sha256:5cc2a2fd93fa2687b44015eee04fb2c3edd9e526bd64bf8bec5ff1e268772e0e"))
                .withEnv("KAFKA_HEAP_OPTS","-Xms256m -Xmx512m")
                .withStartupTimeout(Duration.ofSeconds(90))) {
            postgres.start(); kafka.start();
            String url=postgres.getJdbcUrl(),bootstrap=kafka.getBootstrapServers();
            Flyway.configure().dataSource(url,postgres.getUsername(),postgres.getPassword())
                .schemas("docgrid").defaultSchema("docgrid").load().migrate();
            var jdbc=new JdbcTemplate(new DriverManagerDataSource(url,postgres.getUsername(),postgres.getPassword()));
            jdbc.execute("ALTER ROLE docgrid_relay LOGIN PASSWORD 'synthetic-relay-password'");
            jdbc.execute("ALTER ROLE docgrid_indexer LOGIN PASSWORD 'synthetic-indexer-password'");
            jdbc.execute("ALTER ROLE docgrid_app LOGIN PASSWORD 'synthetic-app-password'");
            jdbc.execute("GRANT USAGE ON SCHEMA docgrid TO docgrid_app");
            String topic="docgrid.t08."+UUID.randomUUID();
            try(var admin=Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG,bootstrap))){
                admin.createTopics(List.of(new NewTopic(topic,1,(short)1))).all().get(15,TimeUnit.SECONDS);
            }
            UUID job=seedJob(jdbc);
            var source=new DriverManagerDataSource(url,"docgrid_app","synthetic-app-password");
            var repository=new JobLifecycleRepository(new JdbcTemplate(source),new DataSourceTransactionManager(source));
            var claim=repository.claimNext("t08-worker").orElseThrow();
            var result=new PublishedResult(PublishedResult.keyFor(job,claim.leaseToken()),200,"b".repeat(64));
            var docker=DockerClientFactory.instance().client();
            boolean paused=false;
            Process relay=null,indexer=null,fault=null;
            try {
                if(!crash){
                    docker.pauseContainerCmd(kafka.getContainerId()).exec();
                    paused=true;
                }
                assertThat(repository.complete(job,claim.leaseToken(),result)).isTrue();
                assertThat(jdbc.queryForObject("SELECT state FROM docgrid.processing_job WHERE id=?",String.class,job)).isEqualTo("SUCCEEDED");
                UUID event=jdbc.queryForObject("SELECT event_id FROM docgrid.outbox_event WHERE aggregate_id=?",UUID.class,job);
                assertThat(event).isNotNull();
                assertThat(published(jdbc,event)).isFalse();
                if(crash){
                    fault=launch("relay","fault",url,bootstrap,topic);
                    await(()->marker("fault","DG014_ACK_BEFORE_MARK "+event),Duration.ofSeconds(45),fault);
                    assertThat(published(jdbc,event)).isFalse();
                    assertThat(attempts(jdbc,event)).isEqualTo(1L);
                    assertThat(jdbc.queryForObject("SELECT claim_token IS NOT NULL AND claim_until>clock_timestamp() FROM docgrid.outbox_event WHERE event_id=?",Boolean.class,event)).isTrue();
                    fault.destroyForcibly();
                    assertThat(fault.waitFor(10,TimeUnit.SECONDS)).isTrue();
                    assertThat(published(jdbc,event)).isFalse();
                    // No SQL manipulation of the lease; the replacement waits for real expiry.
                    relay=launch("relay","replacement",url,bootstrap,topic);
                } else {
                    relay=launch("relay","outage",url,bootstrap,topic);
                    await(()->jdbc.queryForObject("""
                        SELECT delivery_attempts>=1 AND claim_token IS NULL AND published_at IS NULL
                        FROM docgrid.outbox_event WHERE event_id=?
                        """,Boolean.class,event),Duration.ofSeconds(45),relay);
                    assertThat(published(jdbc,event)).isFalse();
                    docker.unpauseContainerCmd(kafka.getContainerId()).exec();
                    paused=false;
                }
                indexer=launch("indexer","indexer",url,bootstrap,topic);
                await(()->published(jdbc,event) && count(jdbc,"docgrid_index.completed_job",event)==1
                    && count(jdbc,"docgrid_index.inbox_event",event)==1,Duration.ofSeconds(90),relay,indexer);
                assertThat(attempts(jdbc,event)).isGreaterThanOrEqualTo(2L);
                assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM docgrid_index.completed_job
                    WHERE event_id=? AND job_id=? AND result_size_bytes=200 AND encode(result_sha256,'hex')=?
                    """,Long.class,event,job,"b".repeat(64))).isEqualTo(1L);
                verifyBrokerAndOffset(bootstrap,topic,event,job,crash?2:1);
                assertThat(count(jdbc,"docgrid_index.completed_job",event)).isEqualTo(1L);
                assertThat(count(jdbc,"docgrid_index.inbox_event",event)).isEqualTo(1L);
                System.out.println(crash?"DG014_T08_ACK_CRASH_VERIFIED":"DG014_T08_BROKER_OUTAGE_VERIFIED");
            } finally {
                try {
                    if(paused)docker.unpauseContainerCmd(kafka.getContainerId()).exec();
                } finally {
                    try {stop(fault);} finally {try {stop(relay);} finally {stop(indexer);}}
                }
            }
        }
    }

    private static UUID seedJob(JdbcTemplate jdbc){
        UUID workspace=UUID.randomUUID(),owner=UUID.randomUUID(),doc=UUID.randomUUID(),
            version=UUID.randomUUID(),object=UUID.randomUUID(),job=UUID.randomUUID();
        jdbc.update("INSERT INTO docgrid.stored_object(id,storage_key,sha256,size_bytes,created_at) VALUES (?,?,?,1,now())",
            object,object.toString(),new byte[32]);
        jdbc.update("INSERT INTO docgrid.document(id,workspace_id,owner_id,title,created_at) VALUES (?,?,?,'T08 fixture',now())",
            doc,workspace,owner);
        jdbc.update("""
            INSERT INTO docgrid.document_version(id,document_id,version_no,object_id,media_type,duplicate_detected_at_upload)
            VALUES (?,?,1,?,'application/pdf',false)
            """,version,doc,object);
        jdbc.update("""
            INSERT INTO docgrid.processing_job(id,document_id,version_id,workspace_id,owner_id,type,processor_version)
            VALUES (?,?,?,?,?,'EXTRACT_TEXT','native-pdf-v1')
            """,job,doc,version,workspace,owner);
        return job;
    }
    private static boolean published(JdbcTemplate j,UUID e){
        return j.queryForObject("SELECT published_at IS NOT NULL FROM docgrid.outbox_event WHERE event_id=?",Boolean.class,e);
    }
    private static long attempts(JdbcTemplate j,UUID e){
        return j.queryForObject("SELECT delivery_attempts FROM docgrid.outbox_event WHERE event_id=?",Long.class,e);
    }
    private static long count(JdbcTemplate j,String table,UUID e){
        return j.queryForObject("SELECT count(*) FROM "+table+" WHERE event_id=?",Long.class,e);
    }
    private void verifyBrokerAndOffset(String bootstrap,String topic,UUID event,UUID job,int expected)throws Exception {
        var partition=new TopicPartition(topic,0);
        try(var consumer=new KafkaConsumer<String,String>(Map.of(
            ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG,bootstrap,
            ConsumerConfig.GROUP_ID_CONFIG,"result-index-v1",
            ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG,StringDeserializer.class,
            ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG,StringDeserializer.class,
            ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG,false,
            ConsumerConfig.DEFAULT_API_TIMEOUT_MS_CONFIG,5000))){
            // Manual assignment does not participate in the indexer's consumer-group rebalance.
            consumer.assign(List.of(partition));
            consumer.seekToBeginning(List.of(partition));
            long end=consumer.endOffsets(List.of(partition),Duration.ofSeconds(10)).get(partition);
            assertThat(end).isEqualTo(expected);
            var records=new ArrayList<ConsumerRecord<String,String>>();
            long deadline=System.nanoTime()+Duration.ofSeconds(20).toNanos();
            while(records.size()<expected && System.nanoTime()<deadline)
                consumer.poll(Duration.ofMillis(500)).forEach(records::add);
            assertThat(records).hasSize(expected);
            for(var record:records){
                assertThat(record.key()).isEqualTo(job.toString());
                assertThat(mapper.readTree(record.value()).get("eventId").asText()).isEqualTo(event.toString());
                assertThat(record.value()).isEqualTo(records.getFirst().value());
            }
            // Verify indexer acknowledged every record, including the duplicate.
            deadline=System.nanoTime()+Duration.ofSeconds(30).toNanos();
            while(System.nanoTime()<deadline){
                var offset=consumer.committed(Set.of(partition),Duration.ofSeconds(5)).get(partition);
                if(offset!=null && offset.offset()==end)return;
                Thread.sleep(100);
            }
            throw new AssertionError("Indexer did not commit final broker offset "+end);
        }
    }
    private Process launch(String service,String log,String url,String bootstrap,String topic)throws Exception{
        Path base=Path.of(System.getProperty("docgrid.test."+service+"Dist")).toAbsolutePath();
        String main=service.equals("relay")?"com.codeforgelabs.docgrid.event.RelayMain":"com.codeforgelabs.docgrid.index.IndexerMain";
        String cp=base.resolve("classes")+java.io.File.pathSeparator+base.resolve("lib")+java.io.File.separator+"*";
        if(log.equals("fault")){
            cp=Path.of(RelayAckBarrierMain.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                +java.io.File.pathSeparator+cp;
            main=RelayAckBarrierMain.class.getName();
        }
        Path javaExe=Path.of(System.getProperty("java.home"),"bin",
            System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win")?"java.exe":"java");
        var builder=new ProcessBuilder(javaExe.toString(),"-Duser.timezone=UTC","-Xms32m","-Xmx192m","-cp",cp,main);
        var env=builder.environment();env.clear();
        for(String key:List.of("SystemRoot","WINDIR","TEMP","TMP")){
            String value=System.getenv(key);if(value!=null)env.put(key,value);
        }
        env.put("DOCGRID_EVENT_DB_URL",url);
        env.put("DOCGRID_EVENT_KAFKA_BOOTSTRAP",bootstrap);
        env.put("DOCGRID_EVENT_TOPIC",topic);
        if(service.equals("relay"))env.put("DOCGRID_DB_RELAY_PASSWORD","synthetic-relay-password");
        else env.put("DOCGRID_DB_INDEXER_PASSWORD","synthetic-indexer-password");
        builder.redirectErrorStream(true).redirectOutput(temp.resolve(log+".log").toFile());
        return builder.start();
    }
    private boolean marker(String log,String value){
        try{return Files.readString(temp.resolve(log+".log")).contains(value);}
        catch(java.io.IOException e){return false;}
    }
    private void await(BooleanSupplier condition,Duration timeout,Process... processes)throws Exception{
        long deadline=System.nanoTime()+timeout.toNanos();
        while(System.nanoTime()<deadline){
            for(Process p:processes)if(!p.isAlive())throw new AssertionError("Child exited: "+logs());
            if(condition.getAsBoolean())return;
            Thread.sleep(100);
        }
        throw new AssertionError("Recovery condition not observed: "+logs());
    }
    private String logs(){
        var b=new StringBuilder();
        for(String name:List.of("outage","fault","replacement","indexer")){
            try{b.append(name).append(": ").append(Files.readString(temp.resolve(name+".log"))).append('\n');}
            catch(java.io.IOException ignored){}
        }
        return b.toString();
    }
    private static void stop(Process p)throws Exception{
        if(p!=null && p.isAlive()){
            p.destroy();
            if(!p.waitFor(5,TimeUnit.SECONDS)){p.destroyForcibly();assertThat(p.waitFor(10,TimeUnit.SECONDS)).isTrue();}
        }
    }
}
