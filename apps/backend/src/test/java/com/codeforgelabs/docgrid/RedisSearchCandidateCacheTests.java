package com.codeforgelabs.docgrid;

import com.codeforgelabs.docgrid.index.IndexSearchRepository.Hit;
import com.codeforgelabs.docgrid.index.RedisSearchCandidateCache;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(90)
class RedisSearchCandidateCacheTests {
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
            assertEquals(expected,c.find(w,o,"invoice",50,()->{calls.incrementAndGet();return expected;}));
            assertEquals(expected,c.find(w,o,"invoice",50,()->{calls.incrementAndGet();return List.of();}));
            assertEquals(1,calls.get());
        }
    }
    @Test void isolatesOwnerWorkspaceQueryAndCandidateLimit(){
        UUID w=UUID.randomUUID(),o=UUID.randomUUID(),other=UUID.randomUUID(),otherW=UUID.randomUUID();
        var expected=List.of(hit(w,o));
        try(var c=cache(redis,15)){
            c.find(w,o,"invoice",50,()->expected);
            var differentOwner=List.of(hit(w,other));var differentWorkspace=List.of(hit(otherW,o));
            assertEquals(differentOwner,c.find(w,other,"invoice",50,()->differentOwner));
            assertEquals(differentWorkspace,c.find(otherW,o,"invoice",50,()->differentWorkspace));
            assertTrue(c.find(w,o,"other query",50,List::of).isEmpty());
            assertTrue(c.find(w,o,"invoice",1,List::of).isEmpty());
            assertEquals(expected,c.find(w,o,"invoice",50,List::of));
        }
    }
    @Test void ttlExpiresWithoutCachingEmptyResults()throws Exception{
        UUID w=UUID.randomUUID(),o=UUID.randomUUID();var expected=List.of(hit(w,o));
        try(var c=cache(redis,1)){
            c.find(w,o,"expire",50,()->expected);
            assertEquals(expected,c.find(w,o,"expire",50,List::of));
            var calls=new AtomicInteger();long deadline=System.nanoTime()+java.time.Duration.ofSeconds(8).toNanos();
            while(System.nanoTime()<deadline&&calls.get()==0){
                Thread.sleep(100);
                c.find(w,o,"expire",50,()->{calls.incrementAndGet();return List.of();});
            }
            assertEquals(1,calls.get());
            assertEquals(expected,c.find(w,o,"expire",50,()->expected));
        }
    }
    @Test void stoppedRedisFallsBackAndDatabaseFailurePropagates(){
        UUID w=UUID.randomUUID(),o=UUID.randomUUID();var expected=List.of(hit(w,o));
        try(var unavailable=newRedis()){
            unavailable.start();
            try(var c=cache(unavailable,15)){
                assertEquals(expected,c.find(w,o,"outage",50,()->expected));
                unavailable.stop();
                assertEquals(expected,c.find(w,o,"new query",50,()->expected));
                assertThrows(IllegalStateException.class,
                    ()->c.find(w,o,"new query",50,()->{throw new IllegalStateException("database unavailable");}));
            }
        }
    }
}
