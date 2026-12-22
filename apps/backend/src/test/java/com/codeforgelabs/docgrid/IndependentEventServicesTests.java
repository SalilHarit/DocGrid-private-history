package com.codeforgelabs.docgrid;

import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.*;

class IndependentEventServicesTests {
    @TempDir Path temp;
    private static final JsonMapper mapper=JsonMapper.builder().build();
    private static Path dist(String service){
        return Path.of(System.getProperty("docgrid.test."+service+"Dist")).toAbsolutePath();
    }

    @Test void distributionsKeepRuntimeBoundaries(){
        for(String service:List.of("relay","indexer")){
            Path base=dist(service);
            assertThat(Files.isDirectory(base.resolve("lib"))).isTrue();
            assertThat(Files.exists(base.resolve("classes/com/codeforgelabs/docgrid/DocGridApplication.class"))).isFalse();
            String own=service.equals("relay")?"event/RelayMain":"index/IndexerMain";
            String other=service.equals("relay")?"index/IndexerMain":"event/RelayMain";
            assertThat(Files.exists(base.resolve("classes/com/codeforgelabs/docgrid/"+own+".class"))).isTrue();
            assertThat(Files.exists(base.resolve("classes/com/codeforgelabs/docgrid/"+other+".class"))).isFalse();
            assertThat(Files.exists(base.resolve("classes/logback.xml"))).isTrue();
            try(var jars=Files.list(base.resolve("lib"))){
                var names=jars.map(p->p.getFileName().toString()).toList();
                assertThat(names).anyMatch(n->n.startsWith("postgresql-"));
                assertThat(names).anyMatch(n->n.startsWith("kafka-clients-"));
                assertThat(names).noneMatch(n->n.matches("(?i).*(spring-boot|hibernate|flyway|tomcat|pdfbox|hikaricp|testcontainers).*"));
            }catch(java.io.IOException e){throw new AssertionError(e);}
        }
    }

    private Process launch(String service,String url,String bootstrap,String topic) throws Exception{
        Path base=dist(service);
        String main=service.equals("relay")?"com.codeforgelabs.docgrid.event.RelayMain":"com.codeforgelabs.docgrid.index.IndexerMain";
        Path javaExe=Path.of(System.getProperty("java.home"),"bin",
            System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win")?"java.exe":"java");
        var builder=new ProcessBuilder(javaExe.toString(),"-Xms32m","-Xmx192m","-cp",
            base.resolve("classes")+java.io.File.pathSeparator+base.resolve("lib").toString()+java.io.File.separator+"*",main);
        var env=builder.environment();env.clear();
        for(String key:List.of("SystemRoot","WINDIR","TEMP","TMP")){
            String value=System.getenv(key);if(value!=null)env.put(key,value);
        }
        env.put("DOCGRID_EVENT_DB_URL",url);
        env.put("DOCGRID_EVENT_KAFKA_BOOTSTRAP",bootstrap);
        env.put("DOCGRID_EVENT_TOPIC",topic);
        if(service.equals("relay"))env.put("DOCGRID_DB_RELAY_PASSWORD","synthetic-relay-password");
        else env.put("DOCGRID_DB_INDEXER_PASSWORD","synthetic-indexer-password");
        builder.redirectErrorStream(true).redirectOutput(temp.resolve(service+".log").toFile());
        return builder.start();
    }

    private void await(java.util.function.BooleanSupplier condition,Duration timeout,Process... processes)throws Exception{
        long deadline=System.nanoTime()+timeout.toNanos();
        while(System.nanoTime()<deadline){
            for (Process p : processes) {
    if (!p.isAlive()) {
        String details = "";
        for (String name : List.of("relay.log", "indexer.log")) {
            Path log = temp.resolve(name);
            if (Files.exists(log)) {
                details += "\n" + name + ":\n" + Files.readString(log);
            }
        }
        throw new AssertionError(
            "Independent JVM terminated; PID=" + p.pid()
            + "; exit=" + p.exitValue() + details);
    }
}
            if(condition.getAsBoolean())return;
            Thread.sleep(100);
        }
        throw new AssertionError("Independent service condition not observed: "+temp);
    }
    private static void stop(Process process)throws Exception{
        if(process!=null && process.isAlive()){
            process.destroy();
            if(!process.waitFor(5,TimeUnit.SECONDS)){
                process.destroyForcibly();
                assertThat(process.waitFor(10,TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    @Test @Timeout(150) void packagedRelayAndIndexerDeliverOneDurableProjection() throws Exception{
        try(var postgres=PostgreSqlMigrationTests.newPostgres();
            var kafka=new KafkaContainer(DockerImageName.parse("apache/kafka@sha256:5cc2a2fd93fa2687b44015eee04fb2c3edd9e526bd64bf8bec5ff1e268772e0e"))
               .withEnv("KAFKA_HEAP_OPTS","-Xms256m -Xmx512m").withStartupTimeout(Duration.ofSeconds(90))){
            postgres.start();kafka.start();
            Flyway.configure().dataSource(postgres.getJdbcUrl(),postgres.getUsername(),postgres.getPassword())
                .schemas("docgrid").defaultSchema("docgrid").load().migrate();
            var jdbc=new JdbcTemplate(new DriverManagerDataSource(postgres.getJdbcUrl(),postgres.getUsername(),postgres.getPassword()));
            jdbc.execute("ALTER ROLE docgrid_relay LOGIN PASSWORD 'synthetic-relay-password'");
            jdbc.execute("ALTER ROLE docgrid_indexer LOGIN PASSWORD 'synthetic-indexer-password'");
            String topic="docgrid.independent."+UUID.randomUUID();
            try(var client=Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG,kafka.getBootstrapServers()))){
                client.createTopics(List.of(new NewTopic(topic,3,(short)1))).all().get(15,TimeUnit.SECONDS);
            }
            UUID id=UUID.randomUUID(),job=UUID.randomUUID(),doc=UUID.randomUUID(),version=UUID.randomUUID(),workspace=UUID.randomUUID();
            var payload=mapper.createObjectNode();
            payload.put("jobId",job.toString());payload.put("documentId",doc.toString());
            payload.put("versionId",version.toString());payload.put("workspaceId",workspace.toString());
            payload.put("processorVersion","native-pdf-v1");payload.put("resultSha256","b".repeat(64));payload.put("resultSizeBytes",200);
            jdbc.update("""
                INSERT INTO docgrid.outbox_event(event_id,aggregate_id,aggregate_version,type,schema_version,producer,correlation_id,payload)
                VALUES (?,?,1,'JobCompleted',1,'docgrid-job',?,?::jsonb)
                """,id,job,job,mapper.writeValueAsString(payload));
            Process relay=null,indexer=null;
            try{
                indexer=launch("indexer",postgres.getJdbcUrl(),kafka.getBootstrapServers(),topic);
                relay=launch("relay",postgres.getJdbcUrl(),kafka.getBootstrapServers(),topic);
                await(()->jdbc.queryForObject("""
                    SELECT count(*) FROM docgrid.outbox_event WHERE event_id=? AND published_at IS NOT NULL
                    """,Long.class,id)==1L && jdbc.queryForObject("""
                    SELECT count(*) FROM docgrid_index.completed_job
                    WHERE event_id=? AND job_id=? AND document_id=? AND version_id=?
                      AND workspace_id=? AND result_size_bytes=200 AND encode(result_sha256,'hex')=?
                    """,Long.class,id,job,doc,version,workspace,"b".repeat(64))==1L,
                    Duration.ofSeconds(45),relay,indexer);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM docgrid_index.inbox_event WHERE event_id=?",Long.class,id)).isEqualTo(1L);
                assertThat(relay.pid()).isNotEqualTo(indexer.pid());
                assertThat(relay.pid()).isNotEqualTo(ProcessHandle.current().pid());
                System.out.println("DG014_INDEPENDENT_EVENT_SERVICES_VERIFIED");
            }finally{try{stop(relay);}finally{stop(indexer);}}
        }
    }
}
