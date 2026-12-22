package com.codeforgelabs.docgrid.index;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

public final class IndexResultClient implements AutoCloseable {
    private final URI endpoint;
    private final String basic;
    private final HttpClient http;
    private final JsonMapper json=JsonMapper.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
    private static final int MAX=8*1024*1024;
    private static final Duration TIMEOUT=Duration.ofSeconds(20);

    public IndexResultClient(URI endpoint,String user,String password){
        if(endpoint==null || !"http".equals(endpoint.getScheme()) || !"127.0.0.1".equals(endpoint.getHost())
            || endpoint.getPort()<1 || endpoint.getPort()>65535 || endpoint.getUserInfo()!=null
            || endpoint.getQuery()!=null || endpoint.getFragment()!=null
            || !(endpoint.getPath().isEmpty()||"/".equals(endpoint.getPath()))
            || user==null || !user.matches("[a-zA-Z0-9_-]{1,64}") || password==null || password.length()<32)
            throw new IllegalArgumentException("Explicit loopback index endpoint and credentials required");
        this.endpoint=endpoint;
        basic="Basic "+Base64.getEncoder().encodeToString((user+":"+password).getBytes(StandardCharsets.UTF_8));
        http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER)
            .proxy(ProxySelector.of(null)).build();
    }
    public static final class FetchFailure extends RuntimeException{
        private final IndexWorkRepository.Error code;private final boolean retryable;
        FetchFailure(IndexWorkRepository.Error code,boolean retryable){super(code.name());this.code=code;this.retryable=retryable;}
        public IndexWorkRepository.Error code(){return code;}
        public boolean retryable(){return retryable;}
    }
    public IndexWorkRepository.Result fetch(IndexWorkRepository.Claim c){
        var request=HttpRequest.newBuilder(endpoint.resolve("/internal/v1/index/results/"+c.jobId()+"/"+c.eventId()))
            .timeout(TIMEOUT).header("Authorization",basic).header("X-DocGrid-Indexer","1")
            .header("Accept","application/json").GET().build();
        var future=http.sendAsync(request,info->new BoundedBody());
        HttpResponse<byte[]> response;
        try{response=future.get(TIMEOUT.toMillis(),TimeUnit.MILLISECONDS);}
        catch(InterruptedException e){future.cancel(true);Thread.currentThread().interrupt();throw new FetchFailure(IndexWorkRepository.Error.UNAVAILABLE,true);}
        catch(Exception e){future.cancel(true);throw new FetchFailure(IndexWorkRepository.Error.UNAVAILABLE,true);}
        int status=response.statusCode();
        if(status==401||status==403)throw new FetchFailure(IndexWorkRepository.Error.ACCESS_DENIED,false);
        if(status==404||status==422)throw new FetchFailure(IndexWorkRepository.Error.INVALID_RESULT,false);
        if(status!=200)throw new FetchFailure(IndexWorkRepository.Error.UNAVAILABLE,true);
        if(!response.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT).startsWith("application/json"))
            throw new FetchFailure(IndexWorkRepository.Error.INVALID_RESULT,false);
        try{
            var result=json.readValue(response.body(),IndexWorkRepository.Result.class);
            IndexWorkRepository.validate(c,result);
            return result;
        }catch(Exception e){throw new FetchFailure(IndexWorkRepository.Error.INVALID_RESULT,false);}
    }
    @Override public void close(){http.shutdownNow();}
    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]>{
        private final CompletableFuture<byte[]> result=new CompletableFuture<>();
        private final ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        private Flow.Subscription subscription;
        public CompletionStage<byte[]> getBody(){return result;}
        public void onSubscribe(Flow.Subscription s){subscription=s;s.request(1);}
        public void onNext(List<ByteBuffer> buffers){
            for(var buffer:buffers){
                if(buffer.remaining()>MAX-bytes.size()){
                    subscription.cancel();result.completeExceptionally(new IOException("Index response too large"));return;
                }
                byte[] part=new byte[buffer.remaining()];buffer.get(part);bytes.writeBytes(part);
            }
            subscription.request(1);
        }
        public void onError(Throwable t){result.completeExceptionally(t);}
        public void onComplete(){result.complete(bytes.toByteArray());}
    }
}
