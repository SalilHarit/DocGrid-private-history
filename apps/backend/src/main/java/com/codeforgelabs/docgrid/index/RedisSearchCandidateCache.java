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
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.dao.DataAccessResourceFailureException;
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
    private final ConcurrentHashMap<String,CompletableFuture<List<Hit>>> inFlight=new ConcurrentHashMap<>();
    private final Semaphore distinctLoads=new Semaphore(64);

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

    public List<Hit> find(UUID workspace,UUID owner,UUID generation,String query,int limit,Supplier<List<Hit>> load){
        Objects.requireNonNull(workspace);Objects.requireNonNull(owner);Objects.requireNonNull(generation);
        if(query==null||query.isBlank()||query.indexOf(0)>=0||
            query.getBytes(StandardCharsets.UTF_8).length>256||limit<1||limit>50)
            throw new IllegalArgumentException("Invalid search query or limit");
        String key=key(workspace,owner,generation,query,limit);
        List<Hit> cached=read(key,workspace,owner,limit);
        if(cached!=null)return cached;

        CompletableFuture<List<Hit>> existing=inFlight.get(key);
        if(existing!=null)return await(existing);
        if(!distinctLoads.tryAcquire()){
            existing=inFlight.get(key);
            if(existing!=null)return await(existing);
            throw new DataAccessResourceFailureException("Search cache load capacity exceeded");
        }
        var mine=new CompletableFuture<List<Hit>>();
        existing=inFlight.putIfAbsent(key,mine);
        if(existing!=null){
            distinctLoads.release();
            return await(existing);
        }
        try{
            // Recheck after claiming the miss: another leader may just have populated Redis.
            cached=read(key,workspace,owner,limit);
            List<Hit> hits=cached!=null?cached:List.copyOf(load.get());
            if(cached==null&&!hits.isEmpty()&&valid(hits.toArray(Hit[]::new),workspace,owner,limit))
                write(key,hits);
            mine.complete(hits);
            return hits;
        }catch(RuntimeException|Error failure){
            mine.completeExceptionally(failure);
            throw failure;
        }finally{
            inFlight.remove(key,mine);
            distinctLoads.release();
        }
    }

    private boolean inBackoff(){
        long until=retryAfter.get();
        return until!=0&&System.nanoTime()-until<0;
    }
    private List<Hit> read(String key,UUID workspace,UUID owner,int limit){
        if(inBackoff())return null;
        try{
            String value=redis.opsForValue().get(key);
            if(value!=null&&value.length()<=MAX_VALUE){
                Hit[] hits=json.readValue(value,Hit[].class);
                if(valid(hits,workspace,owner,limit))return List.copyOf(Arrays.asList(hits));
            }
        }catch(RuntimeException failure){backoff();}
        return null;
    }
    private void write(String key,List<Hit> hits){
        if(inBackoff())return;
        try{
            String value=json.writeValueAsString(hits);
            if(value.length()<=MAX_VALUE)redis.opsForValue().set(key,value,ttl);
        }catch(RuntimeException failure){backoff();}
    }
    private static List<Hit> await(CompletableFuture<List<Hit>> shared){
        try{return shared.get(8,TimeUnit.SECONDS);}
        catch(InterruptedException e){
            Thread.currentThread().interrupt();
            throw new DataAccessResourceFailureException("Search load interrupted",e);
        }catch(TimeoutException e){
            // Do not start another DB query on follower timeout.
            throw new DataAccessResourceFailureException("Search load timed out",e);
        }catch(ExecutionException e){
            if(e.getCause() instanceof RuntimeException failure)throw failure;
            if(e.getCause() instanceof Error failure)throw failure;
            throw new DataAccessResourceFailureException("Search load failed",e);
        }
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
    private static String key(UUID workspace,UUID owner,UUID generation,String query,int limit){
        try{
            byte[] digest=MessageDigest.getInstance("SHA-256").digest(query.getBytes(StandardCharsets.UTF_8));
            return "docgrid:search:candidates:v2:"+workspace+":"+owner+":"+generation+":"+limit+":"+HexFormat.of().formatHex(digest);
        }catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    @Override @PreDestroy public void close(){factory.destroy();}
}
