package com.codeforgelabs.docgrid.event;

import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Independent local event relay; no Spring Boot server or migration credentials. */
public final class RelayMain {
    private RelayMain() {}
    public static void main(String[] args) throws Exception {
        java.util.TimeZone.setDefault(
            java.util.TimeZone.getTimeZone("UTC"));
        String url=required("DOCGRID_EVENT_DB_URL");
        String password=required("DOCGRID_DB_RELAY_PASSWORD");
        String bootstrap=required("DOCGRID_EVENT_KAFKA_BOOTSTRAP");
        String topic=required("DOCGRID_EVENT_TOPIC");
        var source=new DriverManagerDataSource(url,"docgrid_relay",password);
        var jdbc=new JdbcTemplate(source);jdbc.setQueryTimeout(5);
        if(!"docgrid_relay".equals(jdbc.queryForObject("SELECT current_user",String.class)))
            throw new IllegalStateException("Unexpected relay DB identity");
        jdbc.execute("SELECT event_id FROM docgrid.outbox_event LIMIT 0");

        var stopped=new AtomicBoolean(false);
        Thread owner=Thread.currentThread();
        Runtime.getRuntime().addShutdownHook(new Thread(()->{
            stopped.set(true);owner.interrupt();
            try{owner.join(20000);}catch(InterruptedException e){Thread.currentThread().interrupt();}
        },"relay-shutdown"));
        try(var publisher=new KafkaOutboxPublisher(bootstrap,topic)){
            var relay=new OutboxRelay(new OutboxRepository(source,60),publisher);
            System.out.println("DG014_RELAY_STARTED");
            while(!stopped.get() && !Thread.currentThread().isInterrupted()){
                try{
                    var result=relay.publishOne();
                    if(result==OutboxRelay.Outcome.EMPTY)Thread.sleep(500);
                    else if(result==OutboxRelay.Outcome.RETRY)Thread.sleep(500);
                }catch(InterruptedException e){Thread.currentThread().interrupt();}
                catch(RuntimeException failure){
                    LoggerFactory.getLogger(RelayMain.class).warn("Relay cycle failed: {}",failure.getClass().getSimpleName());
                    try{Thread.sleep(1000);}catch(InterruptedException e){Thread.currentThread().interrupt();}
                }
            }
        }
    }
    private static String required(String name){
        String value=System.getenv(name);
        if(value==null || value.isBlank())throw new IllegalArgumentException("Missing environment variable: "+name);
        return value;
    }
}
