package com.codeforgelabs.docgrid.index;

import com.codeforgelabs.docgrid.index.IndexSearchRepository.Hit;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Optional Redis acceleration. Cached values are untrusted search candidates, never authorization. */
@Component
@Profile("dev")
@ConditionalOnProperty(name={"docgrid.search.enabled","docgrid.search.cache.enabled"},havingValue="true")
public final class RedisSearchCandidateCache implements AutoCloseable {
    private static final int MAX_VALUE=65536;
    private final LettuceConnectionFactory factory;
    private final StringRedisTemplate redis;
    private final JsonMapper json;
    private final Duration ttl;
    private final AtomicLong retryAfter=new AtomicLong();

    public RedisSearchCandidateCache(JsonMapper json,
            @Value("${docgrid.redis.host:127.0.0.1}") String host,
            @Value("${docgrid.redis.port:56379}") int port,
            @Value("${DOCGRID_REDIS_PASSWORD:}") String password,
            @Value("${docgrid.search.cache.ttl-seconds:15}") int seconds) {
        if(!Set.of("127.0.0.1","localhost","::1").contains(host)||port<1||port>65535
                ||!password.matches("[A-Za-z0-9_-]{32,128}")||seconds<1||seconds>60)
            throw new IllegalArgumentException("Invalid local Redis cache configuration");
        this.json=json;
        this.ttl=Duration.ofSeconds(seconds);
        var server=new RedisStandaloneConfiguration(host,port);
        server.setUsername("docgrid");
        server.setPassword(RedisPassword.of(password));
        var options=ClientOptions.builder()
            .socketOptions(SocketOptions.builder().connectTimeout(Duration.ofMillis(300)).build())
            .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
            .requestQueueSize(128).build();
        var client=LettuceClientConfiguration.builder().clientOptions(options)
            .commandTimeout(Duration.ofMillis(500)).shutdownTimeout(Duration.ZERO).build();
        factory=new LettuceConnectionFactory(server,client);
        factory.afterPropertiesSet();
        redis=new StringRedisTemplate(factory);
    }

    public List<Hit> find(UUID workspace,UUID owner,String query,int limit,Supplier<List<Hit>> load){
        Objects.requireNonNull(workspace);Objects.requireNonNull(owner);
        if(query==null||query.isBlank()||query.indexOf(0)>=0||
            query.getBytes(StandardCharsets.UTF_8).length>256||limit<1||limit>50)
            throw new IllegalArgumentException("Invalid search query or limit");
        long until=retryAfter.get();
        if(until!=0&&System.nanoTime()-until<0)return load.get();
        String key=key(workspace,owner,query,limit);
        try{
            String value=redis.opsForValue().get(key);
            if(value!=null&&value.length()<=MAX_VALUE){
                Hit[] hits=json.readValue(value,Hit[].class);
                if(valid(hits,workspace,owner,limit))return List.copyOf(Arrays.asList(hits));
            }
        }catch(RuntimeException failure){
            backoff();
            return load.get();
        }
        // The database load is deliberately outside both cache exception handlers.
        List<Hit> hits=load.get();
        if(!hits.isEmpty()){
            try{
                String value=json.writeValueAsString(hits);
                if(value.length()<=MAX_VALUE)redis.opsForValue().set(key,value,ttl);
            }catch(RuntimeException failure){backoff();}
        }
        return hits;
    }

    private void backoff(){retryAfter.set(System.nanoTime()+Duration.ofSeconds(2).toNanos());}
    private static boolean valid(Hit[] hits,UUID workspace,UUID owner,int limit){
        if(hits==null||hits.length==0||hits.length>limit)return false;
        var jobs=new HashSet<UUID>();
        for(Hit h:hits){
            if(h==null||h.jobId()==null||h.documentId()==null||h.versionId()==null
                ||!workspace.equals(h.workspaceId())||!owner.equals(h.ownerId())
                ||h.processorVersion()==null||h.processorVersion().isBlank()||h.processorVersion().length()>128
                ||h.resultSha256()==null||!h.resultSha256().matches("[a-f0-9]{64}")
                ||h.resultSizeBytes()<1||h.resultSizeBytes()>8388608
                ||h.chunkNo()<0||h.chunkNo()>132||!Double.isFinite(h.score())||h.score()<0
                ||!jobs.add(h.jobId()))return false;
        }
        return true;
    }
    private static String key(UUID workspace,UUID owner,String query,int limit){
        try{
            byte[] digest=MessageDigest.getInstance("SHA-256").digest(query.getBytes(StandardCharsets.UTF_8));
            return "docgrid:search:candidates:v1:"+workspace+":"+owner+":"+limit+":"+HexFormat.of().formatHex(digest);
        }catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    @Override @PreDestroy public void close(){factory.destroy();}
}
