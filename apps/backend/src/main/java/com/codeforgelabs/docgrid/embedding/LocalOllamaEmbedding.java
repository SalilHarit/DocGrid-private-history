package com.codeforgelabs.docgrid.embedding;

import java.net.*;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import org.springframework.ai.ollama.OllamaEmbeddingModel;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.ollama.api.OllamaEmbeddingOptions;
import org.springframework.ai.ollama.management.ModelManagementOptions;
import org.springframework.ai.ollama.management.PullModelStrategy;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

/** Explicit local-only model client. No Spring component; no automatic startup/model pull. */
public final class LocalOllamaEmbedding implements AutoCloseable {
    public static final String MODEL="nomic-embed-text:v1.5";
    private final HttpClient transport;
    private final BoundedEmbeddingAdapter adapter;
    public LocalOllamaEmbedding(URI base,String expectedDigest){
        if(base==null||!"http".equals(base.getScheme())||!"127.0.0.1".equals(base.getHost())
                ||base.getPort()<1||base.getPort()>65535||base.getUserInfo()!=null
                ||base.getQuery()!=null||base.getFragment()!=null
                ||!(base.getPath().isEmpty()||"/".equals(base.getPath())))
            throw new IllegalArgumentException("Only explicit loopback Ollama URL is allowed");
        if(expectedDigest==null||!expectedDigest.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("Pinned model digest required");
        transport=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER).proxy(ProxySelector.of(null)).build();
        try{
            var requestFactory=new JdkClientHttpRequestFactory(transport);
            requestFactory.setReadTimeout(Duration.ofSeconds(30));
            String url="http://127.0.0.1:"+base.getPort();
            var verifier=RestClient.builder().baseUrl(url).requestFactory(requestFactory).build();
            Runnable identity=()->{
                try{
                    String payload=verifier.get().uri("/api/tags").retrieve().body(String.class);
                    if(payload==null||payload.length()>262144)throw new IllegalStateException("Invalid model inventory");
                    var models=JsonMapper.builder().build().readTree(payload).path("models");
                    int matches=0;
                    for(var entry:models){
                        if(MODEL.equals(entry.path("name").asText())){
                            String actual=entry.path("digest").asText().replaceFirst("^sha256:","");
                            if(!expectedDigest.equals(actual))throw new IllegalStateException("Model identity mismatch");
                            matches++;
                        }
                    }
                    if(matches!=1)throw new IllegalStateException("Pinned local model missing");
                }catch(RuntimeException failure){
                    throw new IllegalStateException("Local model identity unavailable or different");
                }
            };
            identity.run();
            var api=OllamaApi.builder().baseUrl(url)
                .restClientBuilder(RestClient.builder().requestFactory(requestFactory)).build();
            var model=OllamaEmbeddingModel.builder().ollamaApi(api)
                .modelManagementOptions(new ModelManagementOptions(PullModelStrategy.NEVER,
                    List.of(),Duration.ofSeconds(5),1))
                .options(OllamaEmbeddingOptions.builder().model(MODEL).truncate(false)
                    .numCtx(2048).numThread(2).keepAlive("30s").build())
                .build();
            adapter=new BoundedEmbeddingAdapter(model,identity);
        }catch(RuntimeException|Error failure){transport.close();throw failure;}
    }
    public List<float[]> embed(BoundedEmbeddingAdapter.Purpose purpose,List<String> texts){
        return adapter.embed(purpose,texts);
    }
    @Override public void close(){transport.close();}
}
