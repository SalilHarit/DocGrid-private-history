package com.codeforgelabs.docgrid.index;

import java.net.URI;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Independent work process, not the Kafka polling thread. One bounded claim at a time per JVM. */
public final class IndexWorkMain {
    public static void main(String[] args)throws Exception{
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"));
        var source=new DriverManagerDataSource(required("DOCGRID_EVENT_DB_URL"),"docgrid_indexer",
            required("DOCGRID_DB_INDEXER_PASSWORD"));
        var jdbc=new JdbcTemplate(source);jdbc.setQueryTimeout(5);
        if(!"docgrid_indexer".equals(jdbc.queryForObject("SELECT current_user",String.class)))
            throw new IllegalStateException("Unexpected index worker database identity");
        var repo=new IndexWorkRepository(source);
        var stopped=new AtomicBoolean(false);
        Thread owner=Thread.currentThread();
        Runtime.getRuntime().addShutdownHook(new Thread(()->{
            stopped.set(true);owner.interrupt();
            try{owner.join(20000);}catch(InterruptedException e){Thread.currentThread().interrupt();}
        },"index-work-shutdown"));
        try(var api=new IndexResultClient(URI.create(required("DOCGRID_INDEX_API_URL")),required("DOCGRID_INDEXER_USER"),required("DOCGRID_INDEXER_PASSWORD"))){
            System.out.println("DG015_INDEX_WORK_STARTED");
            while(!stopped.get()&&!Thread.currentThread().isInterrupted()){
                try{
                    var next=repo.claim();
                    if(next.isEmpty()){Thread.sleep(500);continue;}
                    var claim=next.get();
                    try{repo.complete(claim,api.fetch(claim));}
                    catch(IndexResultClient.FetchFailure e){
                        // On shutdown leave the lease to expire rather than marking interrupted work.
                        if(!stopped.get()&&!Thread.currentThread().isInterrupted())repo.fail(claim,e.code(),e.retryable());
                    }
                }catch(InterruptedException e){Thread.currentThread().interrupt();}
                catch(RuntimeException e){
                    LoggerFactory.getLogger(IndexWorkMain.class).warn("Index work cycle failed: {}",e.getClass().getSimpleName());
                    try{Thread.sleep(1000);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
                }
            }
        }
    }
    private static String required(String name){
        String value=System.getenv(name);if(value==null||value.isBlank())throw new IllegalArgumentException("Missing environment variable: "+name);
        return value;
    }
}
