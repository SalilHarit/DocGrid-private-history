package com.codeforgelabs.docgrid.index;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.kafka.common.errors.WakeupException;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Independent consumer runtime. Only the indexer database identity is supplied. */
public final class IndexerMain {
    private IndexerMain() {}
    public static void main(String[] args) throws Exception {
        java.util.TimeZone.setDefault(
            java.util.TimeZone.getTimeZone("UTC"));
        String url=required("DOCGRID_EVENT_DB_URL");
        String password=required("DOCGRID_DB_INDEXER_PASSWORD");
        String bootstrap=required("DOCGRID_EVENT_KAFKA_BOOTSTRAP");
        String topic=required("DOCGRID_EVENT_TOPIC");
        var source=new DriverManagerDataSource(url,"docgrid_indexer",password);
        var jdbc=new JdbcTemplate(source);jdbc.setQueryTimeout(5);
        if(!"docgrid_indexer".equals(jdbc.queryForObject("SELECT current_user",String.class)))
            throw new IllegalStateException("Unexpected indexer DB identity");
        jdbc.execute("SELECT event_id FROM docgrid_index.inbox_event LIMIT 0");

        var repository=new InboxRepository(source);
        var stopped=new AtomicBoolean(false);
        var active=new AtomicReference<KafkaInboxConsumer>();
        Thread owner=Thread.currentThread();
        Runtime.getRuntime().addShutdownHook(new Thread(()->{
            stopped.set(true);
            var consumer=active.get();if(consumer!=null)consumer.wakeup();
            try{owner.join(20000);}catch(InterruptedException e){Thread.currentThread().interrupt();}
        },"indexer-shutdown"));
        System.out.println("DG014_INDEXER_STARTED");
        while(!stopped.get()){
            try(var consumer=new KafkaInboxConsumer(bootstrap,topic,"result-index-v1",repository)){
                active.set(consumer);
                while(!stopped.get()){
                    var record=consumer.pollOne(Duration.ofMillis(500));
                    if(record.isPresent())consumer.applyAndAcknowledge(record.get());
                }
            }catch(WakeupException e){
                if(!stopped.get())backoff(stopped);
            }catch(RuntimeException failure){
                LoggerFactory.getLogger(IndexerMain.class).warn("Consumer retry: {}",failure.getClass().getSimpleName());
                backoff(stopped);
            }finally{active.set(null);}
        }
    }
    private static void backoff(AtomicBoolean stopped){
        if(!stopped.get())try{Thread.sleep(1000);}catch(InterruptedException e){Thread.currentThread().interrupt();stopped.set(true);}
    }
    private static String required(String name){
        String value=System.getenv(name);
        if(value==null || value.isBlank())throw new IllegalArgumentException("Missing environment variable: "+name);
        return value;
    }
}
