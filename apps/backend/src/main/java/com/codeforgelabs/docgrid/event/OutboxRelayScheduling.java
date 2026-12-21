package com.codeforgelabs.docgrid.event;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.*;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Component;

@Component
@Profile("dev")
@ConditionalOnProperty(name="docgrid.relay.enabled",havingValue="true")
public final class OutboxRelayScheduling {
    private final KafkaOutboxPublisher publisher;
    private final OutboxRelay relay;
    private final ScheduledExecutorService executor=Executors.newSingleThreadScheduledExecutor(r->new Thread(r,"docgrid-outbox-relay"));
    public OutboxRelayScheduling(@Value("${spring.datasource.url}") String url,
            @Value("${DOCGRID_DB_RELAY_PASSWORD}") String password,
            @Value("${docgrid.relay.bootstrap:127.0.0.1:9092}") String bootstrap,
            @Value("${docgrid.relay.topic:docgrid.events.v1}") String topic) {
        var source=new DriverManagerDataSource(url,"docgrid_relay",password);
        publisher=new KafkaOutboxPublisher(bootstrap,topic);
        relay=new OutboxRelay(new OutboxRepository(source,60),publisher);
    }
    @PostConstruct public void start(){
        executor.scheduleWithFixedDelay(()->{
            try{relay.publishOne();}
            catch(RuntimeException failure){LoggerFactory.getLogger(OutboxRelayScheduling.class)
                    .warn("Relay cycle failed: {}",failure.getClass().getSimpleName());}
        },0,500,TimeUnit.MILLISECONDS);
    }
    @PreDestroy public void stop(){
        executor.shutdownNow();
        try{executor.awaitTermination(30,TimeUnit.SECONDS);}
        catch(InterruptedException e){Thread.currentThread().interrupt();}
        finally{publisher.close();}
    }
}
