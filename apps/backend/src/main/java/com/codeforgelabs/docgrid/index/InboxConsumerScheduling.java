package com.codeforgelabs.docgrid.index;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import org.apache.kafka.common.errors.WakeupException;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Component;

@Component
@Profile("dev")
@ConditionalOnProperty(name="docgrid.index-consumer.enabled",havingValue="true")
public final class InboxConsumerScheduling {
    private final InboxRepository repository;
    private final String bootstrap,topic;
    private volatile boolean stopped;
    private volatile KafkaInboxConsumer active;
    private Thread thread;
    public InboxConsumerScheduling(@Value("${spring.datasource.url}") String url,
            @Value("${DOCGRID_DB_INDEXER_PASSWORD}") String password,
            @Value("${docgrid.index-consumer.bootstrap:127.0.0.1:9092}") String bootstrap,
            @Value("${docgrid.index-consumer.topic:docgrid.events.v1}") String topic){
        repository=new InboxRepository(new DriverManagerDataSource(url,"docgrid_indexer",password));
        this.bootstrap=bootstrap;this.topic=topic;
    }
    @PostConstruct public void start(){
        thread=new Thread(this::run,"docgrid-index-consumer");thread.start();
    }
    private void run(){
        while(!stopped){
            try(var consumer=new KafkaInboxConsumer(bootstrap,topic,"result-index-v1",repository)){
                active=consumer;
                while(!stopped){
                    var record=consumer.pollOne(Duration.ofMillis(500));
                    if(record.isPresent())consumer.applyAndAcknowledge(record.get());
                }
            }catch(WakeupException wakeup){
                if(!stopped)backoff();
            }catch(RuntimeException failure){
                LoggerFactory.getLogger(InboxConsumerScheduling.class)
                    .warn("Index consumer retry: {}",failure.getClass().getSimpleName());
                backoff();
            }finally{active=null;}
        }
    }
    private void backoff(){
        if(!stopped)try{Thread.sleep(1000);}catch(InterruptedException e){Thread.currentThread().interrupt();stopped=true;}
    }
    @PreDestroy public void stop(){
        stopped=true;var consumer=active;
        if(consumer!=null)consumer.wakeup();
        if(thread!=null)try{thread.join(20000);}catch(InterruptedException e){Thread.currentThread().interrupt();}
    }
}
