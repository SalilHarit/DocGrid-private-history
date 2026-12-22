package com.codeforgelabs.docgrid;

import com.codeforgelabs.docgrid.index.IndexSearchRepository.Hit;
import com.codeforgelabs.docgrid.index.RedisSearchCandidateCache;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(90)
class RedisSearchCandidateCacheTests {
    private static final UUID GENERATION=new UUID(0,1);
    private static final String PASSWORD="synthetic-redis-cache-password-123456789";
    static GenericContainer<?> newRedis(){
        return new GenericContainer<>(DockerImageName.parse(System.getProperty("docgrid.test.redisImage")))
            .withEnv("DOCGRID_REDIS_PASSWORD",PASSWORD).withExposedPorts(6379)
            .withCommand("sh","-ec","""
                hash=$(printf '%s' "$DOCGRID_REDIS_PASSWORD" | sha256sum | cut -d ' ' -f 1)
                printf 'user default off\nuser docgrid on #%s ~docgrid:search:* +get +set +ping +hello +client|setinfo +client|setname +select\n' "$hash" > /tmp/docgrid-redis.acl
                exec redis-server --bind 0.0.0.0 --protected-mode yes --aclfile /tmp/docgrid-redis.acl --save "" --appendonly no --maxmemory 64mb --maxmemory-policy allkeys-lru
                """).waitingFor(Wait.forLogMessage(".*Ready to accept connections.*\\n",1));
    }
    private static GenericContainer<?> redis;
    @BeforeAll static void start(){redis=newRedis();redis.start();}
    @AfterAll static void stop(){if(redis!=null)redis.stop();}
    private RedisSearchCandidateCache cache(GenericContainer<?> server,int ttl){
        return new RedisSearchCandidateCache(JsonMapper.builder().build(),server.getHost(),
            server.getMappedPort(6379),PASSWORD,ttl);
    }
    private Hit hit(UUID workspace,UUID owner){
        return new Hit(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),workspace,owner,
            "native-pdf-v1","a".repeat(64),100,0,0.5);
    }
    @Test void repeatedLookupUsesRedisAndDoesNotCallLoader(){
        UUID w=UUID.randomUUID(),o=UUID.randomUUID();var expected=List.of(hit(w,o));
        try(var c=cache(redis,15)){
            var calls=new AtomicInteger();
            assertEquals(expected,c.find(w,o,GENERATION,"invoice",50,()->{calls.incrementAndGet();return expected;}));
            assertEquals(expected,c.find(w,o,GENERATION,"invoice",50,()->{calls.incrementAndGet();return List.of();}));
            assertEquals(1,calls.get());
        }
    }
    @Test void isolatesOwnerWorkspaceQueryAndCandidateLimit(){
        UUID w=UUID.randomUUID(),o=UUID.randomUUID(),other=UUID.randomUUID(),otherW=UUID.randomUUID();
        var expected=List.of(hit(w,o));
        try(var c=cache(redis,15)){
            c.find(w,o,GENERATION,"invoice",50,()->expected);
            var differentOwner=List.of(hit(w,other));var differentWorkspace=List.of(hit(otherW,o));
            assertEquals(differentOwner,c.find(w,other,GENERATION,"invoice",50,()->differentOwner));
            assertEquals(differentWorkspace,c.find(otherW,o,GENERATION,"invoice",50,()->differentWorkspace));
            assertTrue(c.find(w,o,GENERATION,"other query",50,List::of).isEmpty());
            assertTrue(c.find(w,o,GENERATION,"invoice",1,List::of).isEmpty());
            assertEquals(expected,c.find(w,o,GENERATION,"invoice",50,List::of));
        }
    }
    @Test void ttlExpiresWithoutCachingEmptyResults()throws Exception{
        UUID w=UUID.randomUUID(),o=UUID.randomUUID();var expected=List.of(hit(w,o));
        try(var c=cache(redis,1)){
            c.find(w,o,GENERATION,"expire",50,()->expected);
            assertEquals(expected,c.find(w,o,GENERATION,"expire",50,List::of));
            var calls=new AtomicInteger();long deadline=System.nanoTime()+java.time.Duration.ofSeconds(8).toNanos();
            while(System.nanoTime()<deadline&&calls.get()==0){
                Thread.sleep(100);
                c.find(w,o,GENERATION,"expire",50,()->{calls.incrementAndGet();return List.of();});
            }
            assertEquals(1,calls.get());
            assertEquals(expected,c.find(w,o,GENERATION,"expire",50,()->expected));
        }
    }
    @Test void coalescesConcurrentMissesAndSeparatesGenerations()throws Exception{
        UUID w=UUID.randomUUID(),o=UUID.randomUUID();var expected=List.of(hit(w,o));
        var calls=new AtomicInteger();var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        var barrier=new CyclicBarrier(12);
        try(var c=cache(redis,15);var threads=Executors.newFixedThreadPool(12)){
            List<Future<List<Hit>>> futures=new ArrayList<>();
            try{
                for(int i=0;i<12;i++)futures.add(threads.submit(()->{
                    barrier.await(5,TimeUnit.SECONDS);
                    return c.find(w,o,GENERATION,"parallel",50,()->{
                        calls.incrementAndGet();entered.countDown();
                        try{if(!release.await(5,TimeUnit.SECONDS))throw new IllegalStateException("loader barrier timed out");}
                        catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException(e);}
                        return expected;
                    });
                }));
                assertTrue(entered.await(5,TimeUnit.SECONDS));
                release.countDown();
                for(var future:futures)assertEquals(expected,future.get(10,TimeUnit.SECONDS));
                assertEquals(1,calls.get());
                var newResult=List.of(hit(w,o));
                assertEquals(newResult,c.find(w,o,new UUID(0,2),"parallel",50,()->newResult));
                assertEquals(expected,c.find(w,o,GENERATION,"parallel",50,List::of));
            }finally{release.countDown();}
        }
    }
    @Test void loaderExceptionDoesNotPoisonFlightOrCache(){
        UUID w=UUID.randomUUID(),o=UUID.randomUUID();var expected=List.of(hit(w,o));
        try(var c=cache(redis,15)){
            assertThrows(IllegalStateException.class,()->c.find(w,o,GENERATION,"retry",50,()->{
                throw new IllegalStateException("synthetic query failure");
            }));
            assertEquals(expected,c.find(w,o,GENERATION,"retry",50,()->expected));
            assertEquals(expected,c.find(w,o,GENERATION,"retry",50,List::of));
        }
    }
    @Test void stoppedRedisFallsBackAndDatabaseFailurePropagates(){
        UUID w=UUID.randomUUID(),o=UUID.randomUUID();var expected=List.of(hit(w,o));
        try(var unavailable=newRedis()){
            unavailable.start();
            try(var c=cache(unavailable,15)){
                assertEquals(expected,c.find(w,o,GENERATION,"outage",50,()->expected));
                unavailable.stop();
                assertEquals(expected,c.find(w,o,GENERATION,"new query",50,()->expected));
                assertThrows(IllegalStateException.class,
                    ()->c.find(w,o,GENERATION,"new query",50,()->{throw new IllegalStateException("database unavailable");}));
            }
        }
    }
}
